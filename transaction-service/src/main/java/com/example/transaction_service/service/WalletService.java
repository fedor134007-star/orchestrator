package com.example.transaction_service.service;

import com.example.transaction_service.entity.WalletEntity;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.WalletResponse;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** Контракт сервиса кошельков. */
public interface WalletService {

    WalletResponse create(CreateWalletRequest request, UUID userUid);

    WalletResponse get(UUID uid, UUID userUid);

    List<WalletResponse> byUser(UUID userUid);

    /** Справочник доступных типов кошельков. */
    List<net.example.transaction.dto.WalletTypeResponse> walletTypes();

    /** Внутренний доступ без проверки владельца (финализация, перевод на чужой кошелёк). */
    WalletEntity require(UUID uid);

    /** С проверкой владельца: чужой кошелёк → {@code NotFoundException} (404). */
    WalletEntity require(UUID walletUid, UUID userUid);

    /** Валюта кошелька (из типа кошелька). */
    String currencyOf(UUID walletUid);

    /** Условное списание; при нехватке средств — {@code ConflictException}. */
    void debit(UUID walletUid, BigDecimal amount);

    /** Зачисление только на активный кошелёк. */
    void credit(UUID walletUid, BigDecimal amount);
}
