package com.example.transaction_service.controller;

import com.example.transaction_service.service.WalletService;
import net.example.transaction.api.WalletsApiDelegate;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.WalletResponse;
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

    @Override
    public ResponseEntity<WalletResponse> createWallet(CreateWalletRequest createWalletRequest) {
        return ResponseEntity.status(HttpStatus.CREATED).body(walletService.create(createWalletRequest));
    }

    @Override
    public ResponseEntity<WalletResponse> getWallet(String walletUid) {
        return ResponseEntity.ok(walletService.get(UUID.fromString(walletUid)));
    }

    @Override
    public ResponseEntity<List<WalletResponse>> getUserWallets(String userUid) {
        return ResponseEntity.ok(walletService.byUser(UUID.fromString(userUid)));
    }
}
