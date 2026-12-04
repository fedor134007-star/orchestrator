package com.example.transaction_service.repository;

import com.example.transaction_service.entity.OutboxEventEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, UUID> {

    List<OutboxEventEntity> findBySentAtIsNullOrderByCreatedAtAsc(Pageable pageable);

    long countBySentAtIsNull();
}
