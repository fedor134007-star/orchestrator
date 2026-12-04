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

    Optional<TransactionEntity> findByUserUidAndTypeAndIdempotencyKey(UUID userUid,
                                                                      PaymentType type,
                                                                      String idempotencyKey);

    /**
     * Блокировка строки операции для идемпотентной финализации:
     * два одновременных обработчика Kafka не смогут перевести PENDING дважды.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TransactionEntity t where t.uid = :uid")
    Optional<TransactionEntity> findForUpdate(@Param("uid") UUID uid);
}
