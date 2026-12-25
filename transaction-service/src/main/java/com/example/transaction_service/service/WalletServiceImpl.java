package com.example.transaction_service.service;

import com.example.transaction_service.domain.WalletStatus;
import com.example.transaction_service.entity.WalletEntity;
import com.example.transaction_service.entity.WalletTypeEntity;
import com.example.transaction_service.exception.ConflictException;
import com.example.transaction_service.exception.ErrorCode;
import com.example.transaction_service.exception.NotFoundException;
import com.example.transaction_service.exception.RequestValidationException;
import com.example.transaction_service.repository.WalletRepository;
import com.example.transaction_service.repository.WalletTypeRepository;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.WalletResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Кошельки: создание, чтение и изменение баланса. */
@Service
@Transactional
public class WalletServiceImpl implements WalletService {

    private final WalletRepository wallets;
    private final WalletTypeRepository walletTypes;
    private final Clock clock;

    public WalletServiceImpl(WalletRepository wallets, WalletTypeRepository walletTypes, Clock clock) {
        this.wallets = wallets;
        this.walletTypes = walletTypes;
        this.clock = clock;
    }

    public WalletResponse create(CreateWalletRequest request, UUID userUid) {
        WalletTypeEntity type = walletTypes.findById(request.getWalletTypeUid())
                .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_TYPE_NOT_FOUND,
                        "Тип кошелька не найден: " + request.getWalletTypeUid()));
        if (!WalletStatus.ACTIVE.equals(type.getStatus())) {
            throw new ConflictException(ErrorCode.WALLET_TYPE_INACTIVE,
                    "Тип кошелька неактивен: " + type.getUid());
        }
        if (wallets.existsByUserUidAndWalletTypeUid(userUid, type.getUid())) {
            throw new ConflictException(ErrorCode.WALLET_ALREADY_EXISTS,
                    "Кошелёк этого типа уже существует: " + type.getUid());
        }

        WalletEntity wallet = new WalletEntity();
        wallet.setUid(UUID.randomUUID());
        wallet.setCreatedAt(now());
        wallet.setName(request.getName() == null || request.getName().isBlank() ? type.getName() : request.getName());
        wallet.setWalletTypeUid(type.getUid());
        wallet.setUserUid(userUid); // владелец — из токена/заголовка, не из тела
        wallet.setStatus(WalletStatus.ACTIVE);
        wallet.setBalance(BigDecimal.ZERO);

        try {
            return toResponse(wallets.saveAndFlush(wallet));
        } catch (DataIntegrityViolationException duplicate) {
            // Конкурентная вставка: уникальный индекс (user_uid, wallet_type_uid) не дал дубль.
            throw new ConflictException(ErrorCode.WALLET_ALREADY_EXISTS,
                    "Кошелёк этого типа уже существует: " + type.getUid());
        }
    }

    @Transactional(readOnly = true)
    public WalletResponse get(UUID uid, UUID userUid) {
        return toResponse(require(uid, userUid));
    }

    @Transactional(readOnly = true)
    @Override
    public List<net.example.transaction.dto.WalletTypeResponse> walletTypes() {
        return walletTypes.findAll().stream()
                .map(type -> {
                    net.example.transaction.dto.WalletTypeResponse response =
                            new net.example.transaction.dto.WalletTypeResponse();
                    response.setUid(type.getUid());
                    response.setName(type.getName());
                    response.setCurrencyCode(type.getCurrencyCode());
                    response.setStatus(type.getStatus());
                    return response;
                })
                .toList();
    }

    public List<WalletResponse> byUser(UUID userUid) {
        return wallets.findByUserUidOrderByCreatedAtAsc(userUid).stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public WalletEntity require(UUID uid) {
        return wallets.findById(uid)
                .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_NOT_FOUND,
                        "Кошелёк не найден: " + uid));
    }

    @Transactional(readOnly = true)
    public WalletEntity require(UUID walletUid, UUID userUid) {
        return wallets.findByUidAndUserUid(walletUid, userUid)
                .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_NOT_FOUND,
                        "Кошелёк не найден: " + walletUid));
    }

    @Transactional(readOnly = true)
    public WalletEntity requireRecipient(UUID walletUid) {
        return wallets.findById(walletUid)
                .orElseThrow(() -> new NotFoundException(ErrorCode.RECIPIENT_NOT_FOUND,
                        "Кошелёк получателя не найден: " + walletUid));
    }

    @Transactional
    public WalletEntity requireForUpdate(UUID walletUid, UUID userUid) {
        return wallets.findByUidAndUserUidForUpdate(walletUid, userUid)
                .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_NOT_FOUND,
                        "Кошелёк не найден: " + walletUid));
    }

    @Transactional(readOnly = true)
    public String currencyOf(UUID walletUid) {
        WalletEntity wallet = require(walletUid);
        return walletTypes.findById(wallet.getWalletTypeUid())
                .map(WalletTypeEntity::getCurrencyCode)
                .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_TYPE_NOT_FOUND,
                        "Тип кошелька не найден: " + wallet.getWalletTypeUid()));
    }

    /** Условное списание: 0 строк означает недостаток средств или неактивный кошелёк. */
    public void debit(UUID walletUid, UUID userUid, BigDecimal amount) {
        int updated = wallets.debit(walletUid, userUid, amount, now());
        if (updated == 0) {
            WalletEntity wallet = wallets.findByUidAndUserUid(walletUid, userUid)
                    .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_NOT_FOUND,
                            "Кошелёк не найден: " + walletUid));
            if (!WalletStatus.ACTIVE.equals(wallet.getStatus())) {
                throw new ConflictException(ErrorCode.WALLET_NOT_ACTIVE,
                        "Кошелёк неактивен: " + walletUid);
            }
            throw new ConflictException(ErrorCode.INSUFFICIENT_FUNDS,
                    "Недостаточно средств: " + walletUid);
        }
    }

    public void credit(UUID walletUid, UUID userUid, BigDecimal amount) {
        int updated = wallets.credit(walletUid, userUid, amount, now());
        if (updated == 0) {
            WalletEntity wallet = wallets.findByUidAndUserUid(walletUid, userUid)
                    .orElseThrow(() -> new NotFoundException(ErrorCode.WALLET_NOT_FOUND,
                            "Кошелёк не найден: " + walletUid));
            throw new ConflictException(ErrorCode.WALLET_NOT_ACTIVE,
                    "Кошелёк неактивен: " + walletUid);
        }
    }

    private WalletResponse toResponse(WalletEntity wallet) {
        WalletResponse response = new WalletResponse();
        response.setUid(wallet.getUid());
        response.setCreatedAt(wallet.getCreatedAt());
        response.setModifiedAt(wallet.getModifiedAt());
        response.setName(wallet.getName());
        response.setWalletTypeUid(wallet.getWalletTypeUid());
        response.setUserUid(wallet.getUserUid());
        response.setStatus(wallet.getStatus());
        response.setBalance(wallet.getBalance());
        return response;
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }
}
