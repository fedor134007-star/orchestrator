package com.example.transaction_service.controller;

import com.example.transaction_service.security.UserContext;
import com.example.transaction_service.service.WalletService;
import net.example.transaction.api.WalletsApiDelegate;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.WalletListResponse;
import net.example.transaction.dto.WalletResponse;
import net.example.transaction.dto.WalletTypeListResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
public class WalletApiDelegateImpl implements WalletsApiDelegate {

    private final WalletService walletService;

    public WalletApiDelegateImpl(WalletService walletService) {
        this.walletService = walletService;
    }

    private static UUID requireUser() {
        UUID userUid = UserContext.get();
        if (userUid == null) {
            throw new IllegalStateException("X-User-Uid не обработан фильтром");
        }
        return userUid;
    }

    @Override
    public ResponseEntity<WalletResponse> createWallet(CreateWalletRequest createWalletRequest) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(walletService.create(createWalletRequest, requireUser()));
    }

    @Override
    public ResponseEntity<WalletResponse> getWallet(String walletUid) {
        return ResponseEntity.ok(walletService.get(UUID.fromString(walletUid), requireUser()));
    }

    @Override
    public ResponseEntity<WalletListResponse> getUserWallets(String userUid) {
        // Владелец — из заголовка X-User-Uid, а не из пути: чужой список не выдаём.
        List<WalletResponse> items = walletService.byUser(requireUser());
        WalletListResponse response = new WalletListResponse();
        response.setItems(items);
        response.setTotalItems(items.size());
        return ResponseEntity.ok(response);
    }

    @Override
    public ResponseEntity<WalletTypeListResponse> getWalletTypes() {
        WalletTypeListResponse response = new WalletTypeListResponse();
        response.setItems(walletService.walletTypes());
        response.setTotalItems(response.getItems().size());
        return ResponseEntity.ok(response);
    }
}
