package com.example.transaction_service.repository;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.entity.TransactionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface TransactionRepository extends JpaRepository<TransactionEntity, UUID>,
        JpaSpecificationExecutor<TransactionEntity> {

    /** Операция владельца: чужая возвращает пустой Optional (404 для клиента). */
    Optional<TransactionEntity> findByUidAndUserUid(UUID uid, UUID userUid);

    /** Ключ идемпотентности уникален в рамках владельца. */
    Optional<TransactionEntity> findByUserUidAndIdempotencyKey(UUID userUid, String idempotencyKey);

    /** Все ноги заданного типа — recovery-джоб переводов (полный обход шардов). */
    java.util.List<TransactionEntity> findByType(PaymentType type);

    /** Незавершённые ноги заданного типа — кандидаты на восстановление перевода. */
    java.util.List<TransactionEntity> findByTypeAndStatus(PaymentType type, String status);

    /** Парная нога перевода в группе. */
    Optional<TransactionEntity> findByGroupUidAndType(UUID groupUid, PaymentType type);

    /**
     * Блокировка строки операции для идемпотентной финализации:
     * два одновременных обработчика Kafka не смогут перевести PENDING дважды.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TransactionEntity t where t.uid = :uid")
    Optional<TransactionEntity> findForUpdate(@Param("uid") UUID uid);

    /**
     * Блокировка строки операции владельца (отмена): чужая/неизвестная — пусто (404).
     * Тот же защищённый переход PENDING → терминальный статус, что и у финализации.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TransactionEntity t where t.uid = :uid and t.userUid = :userUid")
    Optional<TransactionEntity> findByUidAndUserUidForUpdate(@Param("uid") UUID uid,
                                                             @Param("userUid") UUID userUid);
}
