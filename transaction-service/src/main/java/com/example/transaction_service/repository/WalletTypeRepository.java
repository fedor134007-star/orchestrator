package com.example.transaction_service.repository;

import com.example.transaction_service.entity.WalletTypeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface WalletTypeRepository extends JpaRepository<WalletTypeEntity, UUID> {
}
