package com.example.transaction_service.repository;

import com.example.transaction_service.entity.OutboxEventEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.List;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {

    /**
     * Выборка неотправленных событий с блокировкой FOR UPDATE: параллельные
     * инстансы паблишера не разбирают одни и те же события. (SKIP LOCKED через
     * хинт Hibernate не проходит парсер ShardingSphere — используем FOR UPDATE.)
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<OutboxEventEntity> findBySentAtIsNullOrderByCreatedAtAsc(Pageable pageable);

    long countBySentAtIsNull();
}
