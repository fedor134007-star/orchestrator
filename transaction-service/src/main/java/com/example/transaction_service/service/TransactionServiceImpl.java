package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.entity.WalletEntity;
import com.example.transaction_service.exception.ConflictException;
import com.example.transaction_service.exception.IdempotencyKeyReusedException;
import com.example.transaction_service.exception.NotFoundException;
import com.example.transaction_service.exception.RequestValidationException;
import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.messaging.KafkaTopics;
import com.example.transaction_service.repository.TransactionRepository;
import jakarta.persistence.criteria.Predicate;
import net.example.transaction.dto.TransactionConfirmRequest;
import net.example.transaction.dto.TransactionConfirmResponse;
import net.example.transaction.dto.TransactionInitRequest;
import net.example.transaction.dto.TransactionInitResponse;
import net.example.transaction.dto.TransactionStatusResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Сценарии transaction-service.
 *
 * <p>{@code init} ничего не пишет в БД. {@code confirm} — единственная точка создания записи;
 * для deposit/withdrawal исходящее событие пишется в outbox в той же транзакции.</p>
 */
@Service
public class TransactionServiceImpl implements TransactionService {

    private final WalletService walletService;
    private final TransactionRepository transactions;
    private final OutboxService outbox;
    private final ConditionCalculator conditions;
    private final KafkaTopics topics;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final TransactionMetrics metrics;

    public TransactionServiceImpl(WalletService walletService,
                              TransactionRepository transactions,
                              OutboxService outbox,
                              ConditionCalculator conditions,
                              KafkaTopics topics,
                              Clock clock,
                              TransactionTemplate transactionTemplate,
                              TransactionMetrics metrics) {
        this.walletService = walletService;
        this.transactions = transactions;
        this.outbox = outbox;
        this.conditions = conditions;
        this.topics = topics;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.metrics = metrics;
    }

    // ------------------------------------------------------------------ init

    @Transactional(readOnly = true)
    public TransactionInitResponse init(String type, TransactionInitRequest request, UUID userUid) {
        PaymentType paymentType = parseType(type);
        WalletEntity wallet = walletService.require(request.getWalletUid(), userUid);
        boolean ownTransfer = ownTransfer(paymentType, wallet, request.getTargetWalletUid());

        BigDecimal amount = request.getAmount();
        BigDecimal fee = conditions.fee(paymentType, amount, ownTransfer);
        BigDecimal total = conditions.total(paymentType, amount, ownTransfer);

        boolean available = switch (paymentType) {
            case DEPOSIT -> true;
            case WITHDRAWAL, TRANSFER -> wallet.getBalance().compareTo(total) >= 0;
            case TRANSFER_OUT, TRANSFER_IN -> throw new IllegalStateException("Ноги перевода не инициализируются");
        };

        TransactionInitResponse response = new TransactionInitResponse();
        response.setType(TransactionInitResponse.TypeEnum.valueOf(paymentType.name()));
        response.setFee(fee);
        response.setTotalAmount(total);
        response.setAvailable(available);
        response.setCurrency(walletService.currencyOf(wallet.getUid()));
        response.setComment(request.getComment());
        return response;
    }

    // --------------------------------------------------------------- confirm

    public TransactionConfirmResponse confirm(String type, TransactionConfirmRequest request, UUID userUid) {
        PaymentType paymentType = parseType(type);
        WalletEntity wallet = walletService.require(request.getWalletUid(), userUid);
        String idempotencyKey = requireValidIdempotencyKey(request.getIdempotencyKey());
        String requestHash = hashConfirm(paymentType, request);

        // Последовательный повтор: то же тело — исходный результат, другое — 409.
        Optional<TransactionEntity> existing = findByIdempotencyKey(wallet, idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }

        try {
            return transactionTemplate.execute(status -> toConfirmResponse(
                    doCreate(paymentType, wallet, request, idempotencyKey, requestHash)));
        } catch (DataIntegrityViolationException duplicate) {
            // Конкурентный повтор: уникальный индекс (user_uid, idempotency_key)
            // не дал вставить дубль. Транзакция откатилась — читаем исходную операцию
            // в новой транзакции и возвращаем её клиенту как успешный повтор.
            return findByIdempotencyKey(wallet, idempotencyKey)
                    .map(found -> replay(found, requestHash))
                    .orElseThrow(() -> duplicate);
        }
    }

    /** Повтор с тем же телом — исходный результат; с другим — 409 IDEMPOTENCY_KEY_REUSED. */
    private TransactionConfirmResponse replay(TransactionEntity existing, String requestHash) {
        if (existing.getRequestHash() != null && existing.getRequestHash().equals(requestHash)) {
            return toConfirmResponse(existing);
        }
        throw new IdempotencyKeyReusedException(
                "Ключ идемпотентности уже использован с другим запросом: " + existing.getIdempotencyKey());
    }

    private Optional<TransactionEntity> findByIdempotencyKey(WalletEntity wallet, String idempotencyKey) {
        return transactions.findByUserUidAndIdempotencyKey(wallet.getUserUid(), idempotencyKey);
    }

    /** Ключ идемпотентности обязателен: 16–64 символа. */
    private String requireValidIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() < 16 || idempotencyKey.length() > 64) {
            throw new RequestValidationException(Map.of("idempotencyKey",
                    "Обязателен, длина от 16 до 64 символов"));
        }
        return idempotencyKey;
    }

    /** Свой перевод (между кошельками одного владельца) — без комиссии. */
    private boolean ownTransfer(PaymentType type, WalletEntity wallet, UUID targetWalletUid) {
        if (type != PaymentType.TRANSFER || targetWalletUid == null) {
            return false;
        }
        return walletService.require(targetWalletUid).getUserUid().equals(wallet.getUserUid());
    }

    /** SHA-256 канонического тела запроса: тип + кошелёк + сумма (+ получатель для перевода). */
    private String hashConfirm(PaymentType paymentType, TransactionConfirmRequest request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String canonical = paymentType.name() + "|" + request.getWalletUid() + "|"
                    + request.getAmount() + "|" + request.getTargetWalletUid();
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 недоступен", ex);
        }
    }

    /** Создание операции — выполняется в отдельной транзакции через {@link TransactionTemplate}. */
    private TransactionEntity doCreate(PaymentType paymentType, WalletEntity wallet,
                                       TransactionConfirmRequest request, String idempotencyKey,
                                       String requestHash) {
        BigDecimal amount = request.getAmount();
        boolean ownTransfer = ownTransfer(paymentType, wallet, request.getTargetWalletUid());
        BigDecimal fee = conditions.fee(paymentType, amount, ownTransfer);
        BigDecimal total = conditions.total(paymentType, amount, ownTransfer);
        OffsetDateTime now = OffsetDateTime.now(clock);
        UUID transactionId = UUID.randomUUID();

        return switch (paymentType) {
            case DEPOSIT -> {
                TransactionEntity tx = newTransaction(transactionId, wallet, amount, fee, paymentType,
                        TransactionStatus.PENDING, now);
                tx.setIdempotencyKey(idempotencyKey);
                tx.setRequestHash(requestHash);
                transactions.saveAndFlush(tx);
                metrics.created(paymentType, tx.getStatus());
                outbox.enqueue(transactionId, tx.getUserUid(), topics.depositRequested(), depositRequested(tx));
                yield tx;
            }
            case WITHDRAWAL -> {
                walletService.debit(wallet.getUid(), total);
                TransactionEntity tx = newTransaction(transactionId, wallet, amount, fee, paymentType,
                        TransactionStatus.PENDING, now);
                tx.setIdempotencyKey(idempotencyKey);
                tx.setRequestHash(requestHash);
                transactions.saveAndFlush(tx);
                metrics.created(paymentType, tx.getStatus());
                outbox.enqueue(transactionId, tx.getUserUid(), topics.withdrawalRequested(), withdrawalRequested(tx));
                yield tx;
            }
            case TRANSFER -> {
                if (request.getTargetWalletUid() == null) {
                    throw new RequestValidationException(
                            Map.of("targetWalletUid", "Обязателен для transfer"));
                }
                WalletEntity target = walletService.require(request.getTargetWalletUid());
                if (target.getUid().equals(wallet.getUid())) {
                    throw new RequestValidationException(
                            Map.of("targetWalletUid", "Нельзя перевести на тот же кошелёк"));
                }
                if (!walletService.currencyOf(wallet.getUid())
                        .equals(walletService.currencyOf(target.getUid()))) {
                    throw new ConflictException("Валюты кошельков не совпадают");
                }

                walletService.debit(wallet.getUid(), total);
                walletService.credit(target.getUid(), amount);

                // Перевод разбит на две ноги; обе фиксируются одной XA-транзакцией.
                TransactionEntity outLeg = newTransaction(transactionId, wallet, amount, fee,
                        PaymentType.TRANSFER_OUT, TransactionStatus.COMPLETED, now);
                outLeg.setTargetWalletUid(target.getUid());
                outLeg.setGroupUid(transactionId);
                outLeg.setIdempotencyKey(idempotencyKey);
                outLeg.setRequestHash(requestHash);
                transactions.saveAndFlush(outLeg);

                TransactionEntity inLeg = newTransaction(UUID.randomUUID(), target, amount,
                        BigDecimal.ZERO, PaymentType.TRANSFER_IN, TransactionStatus.COMPLETED, now);
                inLeg.setGroupUid(transactionId);
                transactions.saveAndFlush(inLeg);

                metrics.created(paymentType, TransactionStatus.COMPLETED);
                yield outLeg;
            }
            case TRANSFER_OUT, TRANSFER_IN -> throw new IllegalStateException(
                    "Ноги перевода создаются только внутри TRANSFER-ветки");
        };
    }

    /** Ноги перевода наружу отдаются как один тип TRANSFER. */
    private String publicType(PaymentType type) {
        return switch (type) {
            case TRANSFER_OUT, TRANSFER_IN -> PaymentType.TRANSFER.name();
            default -> type.name();
        };
    }

    // ---------------------------------------------------------------- status

    @Transactional(readOnly = true)
    public TransactionStatusResponse status(UUID transactionId, UUID userUid) {
        return toStatusResponse(transactions.findByUidAndUserUid(transactionId, userUid)
                .orElseThrow(() -> new NotFoundException("Транзакция не найдена: " + transactionId)));
    }

    @Transactional(readOnly = true)
    public List<TransactionStatusResponse> search(UUID userUid, UUID walletUid, PaymentType type, String status,
                                                  OffsetDateTime dateFrom, OffsetDateTime dateTo,
                                                  int page, int size) {
        PageRequest pageable = PageRequest.of(
                Math.max(page, 0),
                Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));

        return transactions.findAll(searchSpec(userUid, walletUid, type, status, dateFrom, dateTo), pageable)
                .map(this::toStatusResponse)
                .getContent();
    }

    @Override
    @Transactional(readOnly = true)
    public long count(UUID userUid, UUID walletUid, PaymentType type, String status,
                      OffsetDateTime dateFrom, OffsetDateTime dateTo) {
        return transactions.count(searchSpec(userUid, walletUid, type, status, dateFrom, dateTo));
    }

    @Override
    @Transactional
    public TransactionStatusResponse cancel(UUID transactionId, UUID userUid) {
        TransactionEntity transaction = transactions.findByUidAndUserUid(transactionId, userUid)
                .orElseThrow(() -> new NotFoundException("Транзакция не найдена: " + transactionId));

        if (!TransactionStatus.PENDING.equals(transaction.getStatus())) {
            throw new ConflictException("Отменить можно только незавершённую операцию: "
                    + transaction.getStatus());
        }
        if (transaction.getType() == PaymentType.TRANSFER
                || transaction.getType() == PaymentType.TRANSFER_OUT
                || transaction.getType() == PaymentType.TRANSFER_IN) {
            throw new ConflictException("Перевод завершается синхронно и не может быть отменён");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        if (transaction.getType() == PaymentType.WITHDRAWAL) {
            // Возврат списанной суммы вместе с комиссией.
            walletService.credit(transaction.getWalletUid(),
                    transaction.getAmount().add(transaction.getFee()));
        }
        transaction.setStatus(TransactionStatus.CANCELLED);
        transaction.setModifiedAt(now);
        transactions.save(transaction);
        return toStatusResponse(transaction);
    }

    private Specification<TransactionEntity> searchSpec(UUID userUid, UUID walletUid, PaymentType type,
                                                        String status, OffsetDateTime dateFrom,
                                                        OffsetDateTime dateTo) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (userUid != null) {
                predicates.add(cb.equal(root.get("userUid"), userUid));
            }
            if (walletUid != null) {
                predicates.add(cb.equal(root.get("walletUid"), walletUid));
            }
            if (type != null) {
                predicates.add(cb.equal(root.get("type"), type));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (dateFrom != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("createdAt"), dateFrom));
            }
            if (dateTo != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("createdAt"), dateTo));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    // --------------------------------------------------------------- helpers

    private PaymentType parseType(String type) {
        if (type == null) {
            throw new RequestValidationException(Map.of("type", "Тип операции обязателен"));
        }
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "deposit" -> PaymentType.DEPOSIT;
            case "withdrawal" -> PaymentType.WITHDRAWAL;
            case "transfer" -> PaymentType.TRANSFER;
            default -> throw new RequestValidationException(
                    Map.of("type", "Ожидается deposit, withdrawal или transfer"));
        };
    }

    private TransactionEntity newTransaction(UUID id, WalletEntity wallet, BigDecimal amount, BigDecimal fee,
                                             PaymentType type, String status, OffsetDateTime now) {
        TransactionEntity tx = new TransactionEntity();
        tx.setUid(id);
        tx.setCreatedAt(now);
        tx.setModifiedAt(now);
        tx.setUserUid(wallet.getUserUid());
        tx.setWalletUid(wallet.getUid());
        tx.setAmount(amount);
        tx.setType(type);
        tx.setStatus(status);
        tx.setFee(fee);
        return tx;
    }

    private Map<String, Object> depositRequested(TransactionEntity tx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("transactionId", tx.getUid());
        payload.put("userId", tx.getUserUid());
        payload.put("walletId", tx.getWalletUid());
        payload.put("amount", tx.getAmount());
        payload.put("currency", walletService.currencyOf(tx.getWalletUid()));
        payload.put("timestamp", tx.getCreatedAt());
        return payload;
    }

    private Map<String, Object> withdrawalRequested(TransactionEntity tx) {
        Map<String, Object> payload = depositRequested(tx);
        payload.put("destination", tx.getPaymentMethodId() == null
                ? "wallet:" + tx.getWalletUid()
                : "paymentMethod:" + tx.getPaymentMethodId());
        return payload;
    }

    private TransactionConfirmResponse toConfirmResponse(TransactionEntity tx) {
        TransactionConfirmResponse response = new TransactionConfirmResponse();
        response.setTransactionId(tx.getUid());
        response.setStatus(tx.getStatus());
        response.setType(TransactionConfirmResponse.TypeEnum.valueOf(publicType(tx.getType())));
        response.setAmount(tx.getAmount());
        response.setFee(tx.getFee());
        response.setCreatedAt(tx.getCreatedAt());
        return response;
    }

    private TransactionStatusResponse toStatusResponse(TransactionEntity tx) {
        TransactionStatusResponse response = new TransactionStatusResponse();
        response.setTransactionId(tx.getUid());
        response.setUserUid(tx.getUserUid());
        response.setWalletUid(tx.getWalletUid());
        response.setTargetWalletUid(tx.getTargetWalletUid());
        response.setType(TransactionStatusResponse.TypeEnum.valueOf(publicType(tx.getType())));
        response.setStatus(tx.getStatus());
        response.setAmount(tx.getAmount());
        response.setFee(tx.getFee());
        response.setComment(tx.getComment());
        response.setFailureReason(tx.getFailureReason());
        response.setCreatedAt(tx.getCreatedAt());
        response.setModifiedAt(tx.getModifiedAt());
        return response;
    }
}
