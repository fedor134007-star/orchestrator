package com.example.individuals_api.controller;

import com.example.individuals_api.client.TransactionClient;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.TransactionConfirmRequest;
import net.example.transaction.dto.TransactionConfirmResponse;
import net.example.transaction.dto.TransactionInitRequest;
import net.example.transaction.dto.TransactionInitResponse;
import net.example.transaction.dto.TransactionStatusResponse;
import net.example.transaction.dto.WalletResponse;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Проксирование запросов клиента в transaction-service.
 *
 * <p>Клиент обращается только к individuals-api (JWT проверяется на входе),
 * а оркестратор пересылает запрос дальше — как требует ТЗ.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class TransactionProxyController {

    private final TransactionClient transactionClient;

    public TransactionProxyController(TransactionClient transactionClient) {
        this.transactionClient = transactionClient;
    }

    @PostMapping("/wallets")
    public Mono<ResponseEntity<WalletResponse>> createWallet(@RequestBody CreateWalletRequest body) {
        return transactionClient.post("/wallets", body, new ParameterizedTypeReference<>() {
        });
    }

    @GetMapping("/wallets/{walletUid}")
    public Mono<ResponseEntity<WalletResponse>> getWallet(@PathVariable String walletUid) {
        return transactionClient.get("/wallets/" + walletUid, null, new ParameterizedTypeReference<>() {
        });
    }

    @GetMapping("/wallets/user/{userUid}")
    public Mono<ResponseEntity<List<WalletResponse>>> getUserWallets(@PathVariable String userUid) {
        return transactionClient.get("/wallets/user/" + userUid, null, new ParameterizedTypeReference<>() {
        });
    }

    @PostMapping("/transactions/{type}/init")
    public Mono<ResponseEntity<TransactionInitResponse>> init(@PathVariable String type,
                                                          @RequestBody TransactionInitRequest body) {
        return transactionClient.post("/transactions/" + type + "/init", body,
                new ParameterizedTypeReference<>() {
                });
    }

    @PostMapping("/transactions/{type}/confirm")
    public Mono<ResponseEntity<TransactionConfirmResponse>> confirm(@PathVariable String type,
                                                                @RequestBody TransactionConfirmRequest body) {
        return transactionClient.post("/transactions/" + type + "/confirm", body,
                new ParameterizedTypeReference<>() {
                });
    }

    @GetMapping("/transactions/{transactionId}/status")
    public Mono<ResponseEntity<TransactionStatusResponse>> status(@PathVariable String transactionId) {
        return transactionClient.get("/transactions/" + transactionId + "/status", null,
                new ParameterizedTypeReference<>() {
                });
    }

    @GetMapping("/transactions")
    public Mono<ResponseEntity<List<TransactionStatusResponse>>> search(@RequestParam MultiValueMap<String, String> query) {
        return transactionClient.get("/transactions", query, new ParameterizedTypeReference<>() {
        });
    }
}
