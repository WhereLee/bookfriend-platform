package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reclaims overdue holds ({@code expires_at <= now}): hold EXPIRED, frozen funds released, request
 * marked RELEASED/UPSTREAM_FAILED.
 *
 * <p>MONEY-NEW-2: the sweep is isolated per hold — candidates are listed once, then each hold is
 * claimed and released in its own short transaction. A single invariant failure is logged and
 * counted ({@code bf_gateway_holds_expire_failed_total}) and the rest of the batch still proceeds,
 * exactly like the per-request settlement isolation.
 */
@Service
public class HoldSweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldSweeper.class);

    private final WalletService walletService;
    private final ChatRequestMapper chatRequestMapper;
    private final GatewayProperties properties;
    private final GatewayMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public HoldSweeper(
            WalletService walletService,
            ChatRequestMapper chatRequestMapper,
            GatewayProperties properties,
            GatewayMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.walletService = walletService;
        this.chatRequestMapper = chatRequestMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public int sweepExpired() {
        int batchSize = properties.getJobs().getHoldSweepBatchSize();
        Instant now = clock.instant();
        List<String> candidates = walletService.expiredHoldRequestIds(now, batchSize);
        int swept = 0;
        for (String requestId : candidates) {
            try {
                WalletService.ExpiredHold hold = transactionTemplate.execute(status -> {
                    WalletService.ExpiredHold expired = walletService.expireSingle(requestId);
                    if (expired == null) {
                        return null;
                    }
                    chatRequestMapper.markHoldExpired(requestId, clock.instant());
                    return expired;
                });
                if (hold != null) {
                    swept++;
                    metrics.holdExpired();
                    log.info(
                            "expired hold swept",
                            StructuredArguments.kv("event", "hold_expired_swept"),
                            StructuredArguments.kv("outcome", "ok"),
                            StructuredArguments.kv("requestId", hold.requestId()),
                            StructuredArguments.kv("userId", hold.userId()),
                            StructuredArguments.kv("releasedMicros", hold.releasedMicros()),
                            StructuredArguments.kv("settleStatus", "RELEASED"));
                }
            } catch (RuntimeException e) {
                metrics.holdExpireFailed();
                log.error(
                        "hold sweep failed for request; continuing with remaining candidates",
                        StructuredArguments.kv("event", "hold_expire_failed"),
                        StructuredArguments.kv("outcome", "failed"),
                        StructuredArguments.kv("requestId", requestId),
                        e);
            }
        }
        return swept;
    }
}
