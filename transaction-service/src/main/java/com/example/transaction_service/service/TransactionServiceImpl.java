package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.entity.WalletEntity;
import com.example.transaction_service.exception.ConflictException;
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
import java.time.OffsetDateTime;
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
    public TransactionInitResponse init(String type, TransactionInitRequest request) {
        PaymentType paymentType = parseType(type);
        WalletEntity wallet = walletService.require(request.getWalletUid());

        BigDecimal amount = request.getAmount();
        BigDecimal fee = conditions.fee(amount);
        BigDecimal total = conditions.total(amount);

        boolean available = switch (paymentType) {
            case DEPOSIT -> true;
            case WITHDRAWAL, TRANSFER -> wallet.getBalance().compareTo(total) >= 0;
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

    public TransactionConfirmResponse confirm(String type, TransactionConfirmRequest request) {
        PaymentType paymentType = parseType(type);
        WalletEntity wallet = walletService.require(request.getWalletUid());
        String idempotencyKey = request.getIdempotencyKey();

        // Последовательный повтор: возвращаем исходную операцию.
        Optional<TransactionEntity> existing = findByIdempotencyKey(wallet, paymentType, idempotencyKey);
        if (existing.isPresent()) return toConfirmResponse(existing.get());


        try {
            return transactionTemplate.execute(status -> toConfirmResponse(
                    doCreate(paymentType, wallet, request, idempotencyKey)));
        } catch (DataIntegrityViolationException duplicate) {
            // Конкурентный повтор: уникальный индекс (user_uid, type, idempotency_key)
            // не дал вставить дубль. Транзакция откатилась — читаем исходную операцию
            // в новой транзакции и возвращаем её клиенту как успешный повтор.
            return findByIdempotencyKey(wallet, paymentType, idempotencyKey)
                    .map(this::toConfirmResponse)
                    .orElseThrow(() -> duplicate);
        }
    }

    private Optional<TransactionEntity> findByIdempotencyKey(WalletEntity wallet,
                                                             PaymentType paymentType,
                                                             String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return transactions.findByUserUidAndTypeAndIdempotencyKey(
                wallet.getUserUid(), paymentType, idempotencyKey);
    }

    /** Создание операции — выполняется в отдельной транзакции через {@link TransactionTemplate}. */
    private TransactionEntity doCreate(PaymentType paymentType, WalletEntity wallet,
                                       TransactionConfirmRequest request, String idempotencyKey) {
        BigDecimal amount = request.getAmount();
        BigDecimal fee = conditions.fee(amount);
        BigDecimal total = conditions.total(amount);
        OffsetDateTime now = OffsetDateTime.now(clock);
        UUID transactionId = UUID.randomUUID();

        return switch (paymentType) {
            case DEPOSIT -> {
                TransactionEntity tx = newTransaction(transactionId, wallet, amount, fee, paymentType,
                        TransactionStatus.PENDING, now);
                tx.setIdempotencyKey(idempotencyKey);
                transactions.saveAndFlush(tx);
                metrics.created(paymentType, tx.getStatus());
                outbox.enqueue(transactionId, topics.depositRequested(), depositRequested(tx));
                yield tx;
            }
            case WITHDRAWAL -> {
                walletService.debit(wallet.getUid(), total);
                TransactionEntity tx = newTransaction(transactionId, wallet, amount, fee, paymentType,
                        TransactionStatus.PENDING, now);
                tx.setIdempotencyKey(idempotencyKey);
                transactions.saveAndFlush(tx);
                metrics.created(paymentType, tx.getStatus());
                outbox.enqueue(transactionId, topics.withdrawalRequested(), withdrawalRequested(tx));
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

                TransactionEntity tx = newTransaction(transactionId, wallet, amount, fee, paymentType,
                        TransactionStatus.COMPLETED, now);
                tx.setTargetWalletUid(target.getUid());
                tx.setIdempotencyKey(idempotencyKey);
                transactions.saveAndFlush(tx);
                metrics.created(paymentType, tx.getStatus());
                yield tx;
            }
        };
    }

    // ---------------------------------------------------------------- status

    @Transactional(readOnly = true)
    public TransactionStatusResponse status(UUID transactionId) {
        return toStatusResponse(transactions.findById(transactionId)
                .orElseThrow(() -> new NotFoundException("Транзакция не найдена: " + transactionId)));
    }

    @Transactional(readOnly = true)
    public List<TransactionStatusResponse> search(UUID userUid, UUID walletUid, PaymentType type, String status,
                                                  OffsetDateTime dateFrom, OffsetDateTime dateTo,
                                                  int page, int size) {
        Specification<TransactionEntity> spec = (root, query, cb) -> {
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

        PageRequest pageable = PageRequest.of(
                Math.max(page, 0),
                Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));

        return transactions.findAll(spec, pageable).map(this::toStatusResponse).getContent();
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
        response.setType(TransactionConfirmResponse.TypeEnum.valueOf(tx.getType().name()));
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
        response.setType(TransactionStatusResponse.TypeEnum.valueOf(tx.getType().name()));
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
