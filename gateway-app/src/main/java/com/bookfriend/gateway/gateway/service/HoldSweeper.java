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
import org.springframework.transaction.annotation.Transactional;

/**
 * Reclaims overdue holds ({@code expires_at <= now}) in one transaction: hold EXPIRED, frozen funds
 * released, request marked RELEASED/UPSTREAM_FAILED. Idempotent via conditional state transitions.
 */
@Service
public class HoldSweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldSweeper.class);

    private final WalletService walletService;
    private final ChatRequestMapper chatRequestMapper;
    private final GatewayProperties properties;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public HoldSweeper(
            WalletService walletService,
            ChatRequestMapper chatRequestMapper,
            GatewayProperties properties,
            GatewayMetrics metrics,
            Clock clock) {
        this.walletService = walletService;
        this.chatRequestMapper = chatRequestMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public int sweepExpired() {
        int batchSize = properties.getJobs().getHoldSweepBatchSize();
        Instant now = clock.instant();
        List<WalletService.ExpiredHold> expired = walletService.expireOverdueHolds(batchSize);
        for (WalletService.ExpiredHold hold : expired) {
            chatRequestMapper.markHoldExpired(hold.requestId(), now);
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
        return expired.size();
    }
}
