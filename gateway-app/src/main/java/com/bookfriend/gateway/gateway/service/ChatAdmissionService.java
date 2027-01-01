package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.metering.model.PriceSnapshot;
import com.bookfriend.gateway.metering.service.TokenEstimator;
import com.bookfriend.gateway.wallet.service.WalletGate;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Admission transaction: inserts the {@code chat_requests} row with its price snapshot and freezes
 * the estimated maximum cost in the same local transaction. A 402 from the wallet rolls back the
 * whole admission (no request row, no hold). The per-user wallet gate is acquired before the
 * transaction so queued same-wallet requests do not hold pool connections while waiting on the
 * wallet row lock.
 */
@Service
public class ChatAdmissionService {

    private final ChatRequestRecorder recorder;
    private final WalletService walletService;
    private final WalletGate walletGate;
    private final GatewayProperties properties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ChatAdmissionService(
            ChatRequestRecorder recorder,
            WalletService walletService,
            WalletGate walletGate,
            GatewayProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.recorder = recorder;
        this.walletService = walletService;
        this.walletGate = walletGate;
        this.properties = properties;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    public void admit(
            String requestId,
            AuthPrincipal principal,
            String clientFeature,
            String model,
            boolean stream,
            PriceSnapshot price,
            Micros holdMicros) {
        walletGate.run(
                principal.userId(),
                () -> transactionTemplate.executeWithoutResult(status -> {
                    Instant now = clock.instant();
                    Instant expiresAt = now.plusSeconds(properties.getBilling().getHoldTtlSeconds());
                    recorder.admit(
                            requestId,
                            principal,
                            clientFeature,
                            model,
                            stream,
                            price,
                            holdMicros,
                            TokenEstimator.VERSION);
                    walletService.hold(principal.userId(), requestId, holdMicros, expiresAt);
                }));
    }
}
