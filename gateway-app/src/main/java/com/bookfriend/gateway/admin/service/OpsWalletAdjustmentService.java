package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.aop.AuditWriter;
import com.bookfriend.gateway.aop.Idempotent;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.common.trace.TraceContext;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.port.UserLookup;
import com.bookfriend.gateway.port.WalletEvidenceQuery;
import com.bookfriend.gateway.reconciliation.service.ReconciliationService;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Operator manual wallet adjustment: idempotent by {@code Idempotency-Key}, reason mandatory,
 * per-operation amount capped by {@code bf.gateway.ops.max-adjustment-micros}, executed through
 * {@link WalletService#adjust} (guarded ledger pair) and audited both by the outer {@code @AuditLog}
 * aspect and by an in-transaction audit row that commits or rolls back with the ledger.
 */
@Service
public class OpsWalletAdjustmentService {

    private static final int REASON_MAX = 255;
    private static final int KEY_MAX = 128;

    private final UserLookup userLookup;
    private final WalletEvidenceQuery walletEvidenceQuery;
    private final WalletService walletService;
    private final ReconciliationService reconciliationService;
    private final AuditWriter auditWriter;
    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public OpsWalletAdjustmentService(
            UserLookup userLookup,
            WalletEvidenceQuery walletEvidenceQuery,
            WalletService walletService,
            ReconciliationService reconciliationService,
            AuditWriter auditWriter,
            GatewayProperties properties,
            ObjectMapper objectMapper,
            BusinessCalendar calendar,
            Clock clock) {
        this.userLookup = userLookup;
        this.walletEvidenceQuery = walletEvidenceQuery;
        this.walletService = walletService;
        this.reconciliationService = reconciliationService;
        this.auditWriter = auditWriter;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Idempotent(scope = "ops_adjust", key = "#idempotencyKey", userId = "#operatorId")
    @AuditLog(action = "WALLET_ADJUST", targetType = "USER", targetId = "#p2.userId()")
    @Transactional(rollbackFor = Exception.class)
    public AdjustResult adjust(long operatorId, String idempotencyKey, @NotNull AdjustRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > KEY_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少或非法的 Idempotency-Key 请求头");
        }
        if (request.userId() == null || request.userId() <= 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "userId 不合法");
        }
        Bucket bucket = parseBucket(request.bucket());
        long amount = request.amountMicros() == null ? 0L : request.amountMicros();
        if (amount == 0L) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "amountMicros 不能为 0");
        }
        long abs = amount == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(amount);
        long max = properties.getOps().getMaxAdjustmentMicros();
        if (abs > max) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "单次调整金额超过上限 " + max + " micros");
        }
        if (request.userId() == operatorId) {
            // OPS-5: an operator can never credit or debit their own wallet.
            throw new ApiException(ErrorCode.SELF_ADJUSTMENT_FORBIDDEN);
        }
        long dailyLimit = properties.getOps().getDailyAdjustmentLimitMicros();
        if (dailyLimit > 0) {
            Instant now = clock.instant();
            Instant dayStart = calendar.startOfDay(calendar.bizDate(now));
            long bookedToday = walletService.adjustmentsSince(dayStart);
            if (bookedToday + abs > dailyLimit) {
                throw new ApiException(ErrorCode.ADJUSTMENT_DAILY_LIMIT_EXCEEDED);
            }
        }
        String reason = request.reason() == null ? "" : request.reason().trim();
        if (reason.isEmpty() || reason.length() > REASON_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "调账原因必填且不超过 " + REASON_MAX + " 字");
        }
        if (!userLookup.exists(request.userId())) {
            throw new ApiException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        Long reconItemId = request.reconciliationItemId();
        if (reconItemId != null) {
            if (!reconciliationService.isItemOpen(reconItemId)) {
                throw new ApiException(ErrorCode.RECON_ITEM_NOT_OPEN);
            }
        }
        // OPS-9: audit before = the wallet balance snapshot immediately before the adjustment.
        WalletEvidenceQuery.WalletSnapshot before = walletEvidenceQuery.find(request.userId());
        if (before != null) {
            java.util.Map<String, Object> snapshot = new java.util.LinkedHashMap<>();
            snapshot.put("subBalanceMicros", before.subBalanceMicros());
            snapshot.put("subHeldMicros", before.subHeldMicros());
            snapshot.put("packBalanceMicros", before.packBalanceMicros());
            snapshot.put("packHeldMicros", before.packHeldMicros());
            com.bookfriend.gateway.aop.AuditBeforeContext.set(snapshot);
        }
        String entryGroup = walletService.adjust(request.userId(), bucket, amount, reason, operatorId);
        if (reconItemId != null) {
            reconciliationService.markResolvedInTx(
                    reconItemId,
                    ReconciliationService.STATUS_RESOLVED,
                    operatorId,
                    "adjustment " + entryGroup + " amountMicros=" + amount + " reason=" + reason);
        }
        writeInTxAudit(operatorId, request.userId(), bucket.name(), amount, reason, entryGroup, reconItemId);
        return new AdjustResult(entryGroup, request.userId(), bucket.name(), amount, reason, reconItemId);
    }

    private void writeInTxAudit(
            long operatorId,
            long userId,
            String bucket,
            long amountMicros,
            String reason,
            String entryGroup,
            Long reconciliationItemId) {
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("result", "BOOKED");
        after.put("userId", userId);
        after.put("bucket", bucket);
        after.put("amountMicros", amountMicros);
        after.put("reason", reason);
        after.put("entryGroup", entryGroup);
        after.put("reconciliationItemId", reconciliationItemId);
        String afterJson;
        try {
            afterJson = objectMapper.writeValueAsString(after);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize adjustment audit", e);
        }
        auditWriter.writeInTx(
                "USER",
                Long.toString(operatorId),
                "WALLET_ADJUST_BOOKED",
                "LEDGER_GROUP",
                entryGroup,
                null,
                afterJson,
                TraceContext.currentTraceId());
    }

    private static Bucket parseBucket(String raw) {
        if ("SUBSCRIPTION".equals(raw)) {
            return Bucket.SUBSCRIPTION;
        }
        if ("PACK".equals(raw)) {
            return Bucket.PACK;
        }
        throw new ApiException(ErrorCode.INVALID_REQUEST, "bucket 仅支持 SUBSCRIPTION 或 PACK");
    }

    public record AdjustRequest(
            @NotNull @Positive Long userId,
            @NotNull String bucket,
            @NotNull Long amountMicros,
            @NotNull String reason,
            Long reconciliationItemId) {}

    public record AdjustResult(
            String entryGroup,
            long userId,
            String bucket,
            long amountMicros,
            String reason,
            Long reconciliationItemId) {}
}
