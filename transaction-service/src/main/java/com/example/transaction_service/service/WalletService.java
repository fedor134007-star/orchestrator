package com.example.transaction_service.service;

import com.example.transaction_service.entity.WalletEntity;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.WalletResponse;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** Контракт сервиса кошельков. */
public interface WalletService {

    WalletResponse create(CreateWalletRequest request);

    WalletResponse get(UUID uid);

    List<WalletResponse> byUser(UUID userUid);

    /** Кошелёк или {@code NotFoundException}. */
    WalletEntity require(UUID uid);

    /** Валюта кошелька (из типа кошелька). */
    String currencyOf(UUID walletUid);

    /** Условное списание; при нехватке средств — {@code ConflictException}. */
    void debit(UUID walletUid, BigDecimal amount);

    /** Зачисление только на активный кошелёк. */
    void credit(UUID walletUid, BigDecimal amount);
}
