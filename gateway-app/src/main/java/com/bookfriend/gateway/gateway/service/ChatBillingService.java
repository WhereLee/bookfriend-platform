package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.metering.service.TokenEstimator;
import com.bookfriend.gateway.outbox.OutboxAppender;
import com.bookfriend.gateway.port.BillingAlertNotifier;
import com.bookfriend.gateway.port.UsageDiffRecorder;
import com.bookfriend.gateway.wallet.model.SettlementResult;
import com.bookfriend.gateway.wallet.service.SettleInvariantViolationException;
import com.bookfriend.gateway.wallet.service.WalletGate;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Combines wallet settlement/release with the terminal {@code chat_requests} update in one local
 * transaction, so request state and money state can never diverge.
 */
@Service
public class ChatBillingService {

    private static final Logger log = LoggerFactory.getLogger(ChatBillingService.class);
    private static final String SETTLE_STATUS_SETTLED = "SETTLED";
    private static final String HOLD_EXPIRED = "EXPIRED";

    private static final String HOLD_SETTLED = "SETTLED";

    private final WalletService walletService;
    private final ChatRequestRecorder recorder;
    private final UsageDiffRecorder usageDiffRecorder;
    private final BillingAlertNotifier billingAlertNotifier;
    private final OutboxAppender outboxAppender;
    private final ObjectMapper objectMapper;
    private final WalletGate walletGate;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ChatBillingService(
            WalletService walletService,
            ChatRequestRecorder recorder,
            UsageDiffRecorder usageDiffRecorder,
            BillingAlertNotifier billingAlertNotifier,
            OutboxAppender outboxAppender,
            ObjectMapper objectMapper,
            WalletGate walletGate,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.walletService = walletService;
        this.recorder = recorder;
        this.usageDiffRecorder = usageDiffRecorder;
        this.billingAlertNotifier = billingAlertNotifier;
        this.outboxAppender = outboxAppender;
        this.objectMapper = objectMapper;
        this.walletGate = walletGate;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    /**
     * MONEY-6: notifications run after the settlement transaction commits (and never roll it back
     * or extend wallet row locks); failures are logged and swallowed.
     */
    private static void runAfterCommit(Runnable action) {
        Runnable guarded = () -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log.warn(
                        "post-settlement notification failed",
                        StructuredArguments.kv("event", "post_settlement_notify_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        e);
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            guarded.run();
                        }
                    });
        } else {
            guarded.run();
        }
    }

    /** Releases the hold without charge and records the RELEASED terminal state. */
    public void releaseAndRecord(
            String requestId,
            long userId,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs) {
        walletGate.run(
                userId,
                () -> transactionTemplate.executeWithoutResult(statusCode -> {
                    walletService.release(userId, requestId);
                    int released = recorder.markReleased(requestId, status, errorCode, ttftMs, totalMs, upstreamStatus);
                    if (released != 1) {
                        // MONEY-13: the request row must still be HELD when releasing; a miss is an
                        // invariant violation that rolls the transaction back instead of silently
                        // leaving a released hold with a HELD request row.
                        throw new SettleInvariantViolationException(
                                requestId, userId, "release state update affected " + released);
                    }
                }));
    }

    /**
     * MONEY-4: heartbeats the hold expiry while a stream is still producing output. Runs in its
     * own short transaction so a renewal failure never touches the streaming connection state.
     */
    public boolean renewHold(long userId, String requestId, java.time.Instant expiresAt) {
        return Boolean.TRUE.equals(
                transactionTemplate.execute(status -> walletService.renewHold(userId, requestId, expiresAt)));
    }

    /**
     * Charges the settled cost and updates the request row. A late settlement (hold already
     * expired and released) is never auto-charged: it records a reconciliation diff item instead
     * and closes the request with usage recorded and zero cost.
     */
    public SettlementOutcome settleAndRecord(
            String requestId,
            long userId,
            long promptTokens,
            long completionTokens,
            String usageSource,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs,
            Micros cost) {
        return walletGate.call(
                userId,
                () -> transactionTemplate.execute(statusCode -> doSettleAndRecord(
                        requestId,
                        userId,
                        promptTokens,
                        completionTokens,
                        usageSource,
                        status,
                        errorCode,
                        upstreamStatus,
                        ttftMs,
                        totalMs,
                        cost)));
    }

    private SettlementOutcome doSettleAndRecord(
            String requestId,
            long userId,
            long promptTokens,
            long completionTokens,
            String usageSource,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs,
            Micros cost) {
        SettlementResult result = walletService.settle(userId, requestId, cost);
        if (result.settled()) {
            int settledRows = recorder.markSettled(
                    requestId,
                    status,
                    errorCode,
                    usageSource,
                    (int) promptTokens,
                    (int) completionTokens,
                    cost.amount(),
                    TokenEstimator.VERSION,
                    ttftMs,
                    totalMs,
                    upstreamStatus == null ? 200 : upstreamStatus);
            if (settledRows != 1) {
                throw new SettleInvariantViolationException(
                        requestId, userId, "settle state update affected " + settledRows);
            }
            log.info(
                    "chat request settled",
                    StructuredArguments.kv("event", "chat_request_settled"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("requestId", requestId),
                    StructuredArguments.kv("promptTokens", promptTokens),
                    StructuredArguments.kv("completionTokens", completionTokens),
                    StructuredArguments.kv("usageSource", usageSource),
                    StructuredArguments.kv("costMicros", cost.amount()),
                    StructuredArguments.kv("estimated", ChatRequestRecorder.USAGE_SOURCE_ESTIMATED.equals(usageSource)),
                    StructuredArguments.kv("settleStatus", SETTLE_STATUS_SETTLED),
                    StructuredArguments.kv("status", status));
            runAfterCommit(() -> {
                billingAlertNotifier.maybeLowBalance(userId);
                billingAlertNotifier.maybeQuotaWarn(userId);
            });
            return new SettlementOutcome(true, false, SETTLE_STATUS_SETTLED);
        }
        if (HOLD_SETTLED.equals(result.holdStatus())) {
            // Replay of an already-settled request (e.g. SETTLEMENT_RETRY redelivery): no-op.
            return new SettlementOutcome(false, false, result.holdStatus());
        }
        boolean late = HOLD_EXPIRED.equals(result.holdStatus());
        if (late) {
            usageDiffRecorder.recordLateUsage(requestId, userId, cost.amount(), "settlement arrived after hold expiry");
            log.warn(
                    "late usage arrived after hold expiry; not charged automatically",
                    StructuredArguments.kv("event", "late_usage_unsettled"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("requestId", requestId),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("costMicros", cost.amount()),
                    StructuredArguments.kv("holdStatus", result.holdStatus()));
        }
        int closedRows = recorder.markClosedWithUsage(
                requestId,
                status,
                errorCode,
                usageSource,
                (int) promptTokens,
                (int) completionTokens,
                TokenEstimator.VERSION,
                ttftMs,
                totalMs,
                upstreamStatus == null ? 200 : upstreamStatus);
        if (closedRows != 1) {
            throw new SettleInvariantViolationException(
                    requestId, userId, "closed-with-usage state update affected " + closedRows);
        }
        return new SettlementOutcome(false, late, result.holdStatus());
    }

    /**
     * Replay entrypoint for {@code SETTLEMENT_RETRY} messages: runs the same idempotent settlement
     * (hold conditional transition is the anchor, so repeated replays charge nothing twice).
     */
    public SettlementOutcome replaySettlement(
            String requestId,
            long userId,
            long promptTokens,
            long completionTokens,
            String usageSource,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs,
            long costMicros) {
        log.info(
                "settlement retry replay started",
                StructuredArguments.kv("event", "settlement_retry_replay"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("costMicros", costMicros));
        return settleAndRecord(
                requestId,
                userId,
                promptTokens,
                completionTokens,
                usageSource,
                status,
                errorCode,
                upstreamStatus,
                ttftMs,
                totalMs,
                Micros.of(costMicros));
    }

    /**
     * Writes a {@code SETTLEMENT_RETRY} outbox row after a transient settlement persistence
     * failure; must be called outside the failed transaction.
     */
    public void enqueueSettlementRetry(
            String requestId,
            long userId,
            long promptTokens,
            long completionTokens,
            String usageSource,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs,
            long costMicros) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", requestId);
        payload.put("userId", userId);
        payload.put("promptTokens", promptTokens);
        payload.put("completionTokens", completionTokens);
        payload.put("usageSource", usageSource);
        payload.put("status", status);
        payload.put("errorCode", errorCode);
        payload.put("upstreamStatus", upstreamStatus);
        payload.put("ttftMs", ttftMs);
        payload.put("totalMs", totalMs);
        payload.put("costMicros", costMicros);
        try {
            outboxAppender.append(
                    "SETTLEMENT_RETRY",
                    "CHAT_REQUEST",
                    requestId,
                    objectMapper.writeValueAsString(payload),
                    clock.instant());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize settlement retry payload", e);
        }
        log.warn(
                "settlement retry enqueued",
                StructuredArguments.kv("event", "settlement_retry_enqueued"),
                StructuredArguments.kv("outcome", "degraded"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("costMicros", costMicros));
    }

    /** Outcome of {@link #settleAndRecord}. */
    public record SettlementOutcome(boolean charged, boolean late, String holdStatus) {}
}
