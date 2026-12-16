package com.example.individuals_api.controller;

import com.example.individuals_api.client.TransactionClient;
import net.example.transaction.dto.CreateWalletRequest;
import net.example.transaction.dto.TransactionConfirmRequest;
import net.example.transaction.dto.TransactionConfirmResponse;
import net.example.transaction.dto.TransactionInitRequest;
import net.example.transaction.dto.TransactionInitResponse;
import net.example.transaction.dto.TransactionStatusResponse;
import net.example.transaction.dto.WalletListResponse;
import net.example.transaction.dto.WalletResponse;
import net.example.transaction.dto.WalletTypeListResponse;
import net.example.transaction.dto.TransactionSearchResponse;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Проксирование запросов клиента в transaction-service.
 *
 * <p>Клиент обращается только к individuals-api; владелец берётся из JWT
 * (claim user_uid) и передаётся в transaction-service заголовком X-User-Uid,
 * поэтому чужой ресурс отдаётся как 404.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class TransactionProxyController {

    private static final String USER_UID_CLAIM = "user_uid";

    private final TransactionClient transactionClient;

    public TransactionProxyController(TransactionClient transactionClient) {
        this.transactionClient = transactionClient;
    }

    @PostMapping("/wallets")
    public Mono<ResponseEntity<WalletResponse>> createWallet(@RequestBody CreateWalletRequest body,
                                                             @AuthenticationPrincipal Jwt jwt) {
        UUID userUid = tokenUserUid(jwt);
        body.setUserUid(userUid); // владелец — из токена, не из тела
        return transactionClient.post("/wallets", body, new ParameterizedTypeReference<>() {
        }, userUid);
    }

    @GetMapping("/wallets/{walletUid}")
    public Mono<ResponseEntity<WalletResponse>> getWallet(@PathVariable String walletUid,
                                                          @AuthenticationPrincipal Jwt jwt) {
        return transactionClient.get("/wallets/" + walletUid, null, new ParameterizedTypeReference<>() {
        }, tokenUserUid(jwt));
    }

    @GetMapping("/wallets/user/{userUid}")
    public Mono<ResponseEntity<WalletListResponse>> getUserWallets(@PathVariable String userUid,
                                                                   @AuthenticationPrincipal Jwt jwt) {
        // Путь клиента игнорируем: отдаём кошельки только владельца из токена.
        UUID owner = tokenUserUid(jwt);
        return transactionClient.get("/wallets/user/" + owner, null, new ParameterizedTypeReference<>() {
        }, owner);
    }

    @GetMapping("/wallet-types")
    public Mono<ResponseEntity<WalletTypeListResponse>> walletTypes(@AuthenticationPrincipal Jwt jwt) {
        return transactionClient.get("/wallet-types", null, new ParameterizedTypeReference<>() {
        }, tokenUserUid(jwt));
    }

    @PostMapping("/transactions/{type}/init")
    public Mono<ResponseEntity<TransactionInitResponse>> init(@PathVariable String type,
                                                              @RequestBody TransactionInitRequest body,
                                                              @AuthenticationPrincipal Jwt jwt) {
        return transactionClient.post("/transactions/" + type + "/init", body,
                new ParameterizedTypeReference<>() {
                }, tokenUserUid(jwt));
    }

    @PostMapping("/transactions/{type}/confirm")
    public Mono<ResponseEntity<TransactionConfirmResponse>> confirm(@PathVariable String type,
                                                                    @RequestBody TransactionConfirmRequest body,
                                                                    @AuthenticationPrincipal Jwt jwt) {
        return transactionClient.post("/transactions/" + type + "/confirm", body,
                new ParameterizedTypeReference<>() {
                }, tokenUserUid(jwt));
    }

    @GetMapping("/transactions/{transactionId}/status")
    public Mono<ResponseEntity<TransactionStatusResponse>> status(@PathVariable String transactionId,
                                                                  @AuthenticationPrincipal Jwt jwt) {
        return transactionClient.get("/transactions/" + transactionId + "/status", null,
                new ParameterizedTypeReference<>() {
                }, tokenUserUid(jwt));
    }

    @GetMapping("/transactions")
    public Mono<ResponseEntity<TransactionSearchResponse>> search(@RequestParam MultiValueMap<String, String> query,
                                                                  @AuthenticationPrincipal Jwt jwt) {
        return transactionClient.get("/transactions", query, new ParameterizedTypeReference<>() {
        }, tokenUserUid(jwt));
    }

    @PostMapping("/transactions/{transactionId}/cancel")
    public Mono<ResponseEntity<TransactionStatusResponse>> cancel(@PathVariable String transactionId,
                                                                  @AuthenticationPrincipal Jwt jwt) {
        return transactionClient.post("/transactions/" + transactionId + "/cancel", Map.of(),
                new ParameterizedTypeReference<>() {
                }, tokenUserUid(jwt));
    }

    private static UUID tokenUserUid(Jwt jwt) {
        String claim = jwt.getClaimAsString(USER_UID_CLAIM);
        if (claim == null || claim.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "В токене нет " + USER_UID_CLAIM);
        }
        return UUID.fromString(claim);
    }
}
