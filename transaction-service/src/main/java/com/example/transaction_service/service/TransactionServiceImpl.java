package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.entity.WalletEntity;
import com.example.transaction_service.exception.ConflictException;
import com.example.transaction_service.exception.ErrorCode;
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
    private final TransactionTerminalTransition transition;

    public TransactionServiceImpl(WalletService walletService,
                              TransactionRepository transactions,
                              OutboxService outbox,
                              ConditionCalculator conditions,
                              KafkaTopics topics,
                              Clock clock,
                              TransactionTemplate transactionTemplate,
                              TransactionMetrics metrics,
                              TransactionTerminalTransition transition) {
        this.walletService = walletService;
        this.transactions = transactions;
        this.outbox = outbox;
        this.conditions = conditions;
        this.topics = topics;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.metrics = metrics;
        this.transition = transition;
    }

    // ------------------------------------------------------------------ init

    @Transactional(readOnly = true)
    public TransactionInitResponse init(String type, TransactionInitRequest request, UUID userUid) {
        PaymentType paymentType = parseType(type);
        requireValidAmount(request.getAmount());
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
        requireValidAmount(request.getAmount());
        String idempotencyKey = requireValidIdempotencyKey(request.getIdempotencyKey());
        String requestHash = hashConfirm(paymentType, request);

        try {
            return transactionTemplate.execute(status -> {
                // Сериализуем confirm по кошельку владельца: повтор проверяем ДО любого списания.
                WalletEntity wallet = walletService.requireForUpdate(request.getWalletUid(), userUid);
                Optional<TransactionEntity> existing = findByIdempotencyKey(wallet, idempotencyKey);
                if (existing.isPresent()) {
                    return replay(existing.get(), requestHash);
                }
                return toConfirmResponse(doCreate(paymentType, wallet, request, idempotencyKey, requestHash));
            });
        } catch (DataIntegrityViolationException duplicate) {
            // Конкурентный повтор по уникальному индексу (user_uid, idempotency_key):
            // транзакция откатилась — в новой транзакции возвращаем исходную операцию.
            return replayIfExists(userUid, idempotencyKey, requestHash).orElseThrow(() -> duplicate);
        } catch (ConflictException conflict) {
            // Пока ждали блокировку/списание, операция с этим ключом могла успеть создаться
            // (например, повторный вывод при нехватке средств на втором списании).
            return replayIfExists(userUid, idempotencyKey, requestHash).orElseThrow(() -> conflict);
        }
    }

    private Optional<TransactionConfirmResponse> replayIfExists(UUID userUid, String idempotencyKey,
                                                                String requestHash) {
        return transactionTemplate.execute(status ->
                transactions.findByUserUidAndIdempotencyKey(userUid, idempotencyKey)
                        .map(found -> replay(found, requestHash)));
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

    /**
     * Сумма только с точностью до копеек: третий знак после точки отклоняется до расчётов,
     * иначе округление комиссии/итога способно разойтись с сохранённой суммой при возврате.
     */
    private void requireValidAmount(BigDecimal amount) {
        if (amount == null) {
            throw new RequestValidationException(Map.of("amount", "Сумма обязательна"));
        }
        if (amount.scale() > 2) {
            throw new RequestValidationException(Map.of("amount", "Не более 2 знаков после запятой"));
        }
        if (amount.compareTo(new BigDecimal("0.01")) < 0) {
            throw new RequestValidationException(Map.of("amount", "Минимальная сумма — 0.01"));
        }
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
        return walletService.requireRecipient(targetWalletUid).getUserUid().equals(wallet.getUserUid());
    }

    /** SHA-256 канонического тела запроса: тип + кошелёк + сумма (+ получатель для перевода). */
    private String hashConfirm(PaymentType paymentType, TransactionConfirmRequest request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String canonical = paymentType.name() + "|" + request.getWalletUid() + "|"
                    + request.getAmount() + "|" + request.getTargetWalletUid() + "|"
                    + request.getPaymentMethodId();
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
                tx.setPaymentMethodId(request.getPaymentMethodId());
                tx.setIdempotencyKey(idempotencyKey);
                tx.setRequestHash(requestHash);
                transactions.saveAndFlush(tx);
                metrics.created(paymentType, tx.getStatus());
                outbox.enqueue(transactionId, tx.getUserUid(), topics.depositRequested(), depositRequested(tx));
                yield tx;
            }
            case WITHDRAWAL -> {
                walletService.debit(wallet.getUid(), wallet.getUserUid(), total);
                TransactionEntity tx = newTransaction(transactionId, wallet, amount, fee, paymentType,
                        TransactionStatus.PENDING, now);
                tx.setPaymentMethodId(request.getPaymentMethodId());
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
                WalletEntity target = walletService.requireRecipient(request.getTargetWalletUid());
                if (target.getUid().equals(wallet.getUid())) {
                    throw new RequestValidationException(
                            Map.of("targetWalletUid", "Нельзя перевести на тот же кошелёк"));
                }
                if (!walletService.currencyOf(wallet.getUid())
                        .equals(walletService.currencyOf(target.getUid()))) {
                    throw new ConflictException(ErrorCode.CURRENCY_MISMATCH, "Валюты кошельков не совпадают");
                }

                walletService.debit(wallet.getUid(), wallet.getUserUid(), total);
                walletService.credit(target.getUid(), target.getUserUid(), amount);

                // Перевод разбит на две ноги; создаём их PENDING и завершаем после
                // успешных списания/зачисления — незавершённые ноги подхватит recovery.
                TransactionEntity outLeg = newTransaction(transactionId, wallet, amount, fee,
                        PaymentType.TRANSFER_OUT, TransactionStatus.PENDING, now);
                outLeg.setTargetWalletUid(target.getUid());
                outLeg.setGroupUid(transactionId);
                outLeg.setPaymentMethodId(request.getPaymentMethodId());
                outLeg.setIdempotencyKey(idempotencyKey);
                outLeg.setRequestHash(requestHash);
                transactions.saveAndFlush(outLeg);

                TransactionEntity inLeg = newTransaction(UUID.randomUUID(), target, amount,
                        BigDecimal.ZERO, PaymentType.TRANSFER_IN, TransactionStatus.PENDING, now);
                inLeg.setGroupUid(transactionId);
                transactions.saveAndFlush(inLeg);

                outLeg.setStatus(TransactionStatus.COMPLETED);
                outLeg.setModifiedAt(now);
                inLeg.setStatus(TransactionStatus.COMPLETED);
                inLeg.setModifiedAt(now);
                transactions.saveAndFlush(outLeg);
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
                .orElseThrow(() -> new NotFoundException(ErrorCode.TRANSACTION_NOT_FOUND,
                        "Транзакция не найдена: " + transactionId)));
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
        // Владельческая блокировка: отмена и финализация идут через один защищённый переход.
        TransactionEntity transaction = transactions.findByUidAndUserUidForUpdate(transactionId, userUid)
                .orElseThrow(() -> new NotFoundException(ErrorCode.TRANSACTION_NOT_FOUND,
                        "Транзакция не найдена: " + transactionId));

        if (!TransactionStatus.PENDING.equals(transaction.getStatus()) || isTransfer(transaction.getType())) {
            throw new ConflictException(ErrorCode.TRANSACTION_NOT_CANCELLABLE,
                    "Отменить можно только незавершённую операцию: " + transaction.getStatus());
        }

        transition.cancel(transaction);
        return toStatusResponse(transaction);
    }

    private boolean isTransfer(PaymentType type) {
        return type == PaymentType.TRANSFER
                || type == PaymentType.TRANSFER_OUT
                || type == PaymentType.TRANSFER_IN;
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
                if (type == PaymentType.TRANSFER) {
                    // Наружу обе ноги отдаются как TRANSFER — фильтр по нему должен
                    // находить и TRANSFER_OUT, и TRANSFER_IN (и старые TRANSFER).
                    predicates.add(root.get("type").in(
                            PaymentType.TRANSFER, PaymentType.TRANSFER_OUT, PaymentType.TRANSFER_IN));
                } else {
                    predicates.add(cb.equal(root.get("type"), type));
                }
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
