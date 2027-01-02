package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.payment.service.PaymentReconciliationService;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationRunRow;
import com.bookfriend.gateway.reconciliation.service.ReconciliationService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

/** Ops entrypoints for running reconciliations (USAGE/LEDGER/PAYMENT) and reading runs/items. */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsReconciliationService {

    private final ReconciliationService reconciliationService;
    private final PaymentReconciliationService paymentReconciliationService;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public OpsReconciliationService(
            ReconciliationService reconciliationService,
            PaymentReconciliationService paymentReconciliationService,
            BusinessCalendar calendar,
            Clock clock) {
        this.reconciliationService = reconciliationService;
        this.paymentReconciliationService = paymentReconciliationService;
        this.calendar = calendar;
        this.clock = clock;
    }

    @AuditLog(
            action = "RECON_RUN",
            targetType = "RECON_RUN",
            targetId = "#p1 + ':' + (#p2 != null ? #p2 : 'yesterday')")
    public RunResponse run(long operatorId, String kind, LocalDate bizDate) {
        if (kind == null || kind.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "kind 不能为空");
        }
        String normalizedKind = kind.trim();
        LocalDate today = calendar.bizDate(clock.instant());
        LocalDate targetDate = bizDate == null ? today.minusDays(1) : bizDate;
        // OPS-17: bizDate must be a real past/current business day (within the last 365 days).
        if (targetDate.isAfter(today)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "bizDate 不能晚于今天（" + today + "）");
        }
        if (targetDate.isBefore(today.minusDays(365))) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "bizDate 不能早于 365 天前");
        }
        if (ReconciliationService.KIND_PAYMENT.equals(normalizedKind)) {
            int created = paymentReconciliationService.run(targetDate);
            return new RunResponse(normalizedKind, targetDate, null, created);
        }
        if (ReconciliationService.KIND_USAGE.equals(normalizedKind)) {
            ReconciliationService.RunResult result = reconciliationService.runUsage(targetDate);
            return new RunResponse(result.kind(), result.bizDate(), result.checked(), result.created());
        }
        if (ReconciliationService.KIND_LEDGER.equals(normalizedKind)) {
            ReconciliationService.RunResult result = reconciliationService.runLedger(targetDate);
            return new RunResponse(result.kind(), result.bizDate(), result.checked(), result.created());
        }
        throw new ApiException(ErrorCode.INVALID_REQUEST, "kind 仅支持 USAGE、LEDGER 或 PAYMENT");
    }

    public Page<ReconRunView> listRuns(String kind, LocalDate bizDate, Long beforeId, Integer limit) {
        ReconciliationService.Page<ReconciliationRunRow> page =
                reconciliationService.listRuns(kind, bizDate, beforeId, limit);
        return new Page<>(
                page.items().stream().map(OpsReconciliationService::runView).toList(), page.nextBeforeId());
    }

    public Page<ReconItemView> listItems(
            String kind,
            String status,
            String type,
            String requestId,
            String orderNo,
            Long runId,
            Long beforeId,
            Integer limit) {
        ReconciliationService.Page<ReconciliationItemRow> page =
                reconciliationService.listItems(kind, status, type, requestId, orderNo, runId, beforeId, limit);
        return new Page<>(
                page.items().stream().map(OpsReconciliationService::itemView).toList(), page.nextBeforeId());
    }

    public ReconItemView getItem(long itemId) {
        return itemView(reconciliationService.getItem(itemId));
    }

    /** OPS-NEW-3: diff resolution goes through the admin service (no web -> domain call). */
    @AuditLog(action = "RECON_ITEM_RESOLVED_BY_ADMIN", targetType = "RECON_ITEM", targetId = "#p1")
    public ReconItemView resolve(long operatorId, long itemId, String action, String note) {
        return itemView(reconciliationService.resolveItem(operatorId, itemId, action, note));
    }

    private static ReconRunView runView(ReconciliationRunRow row) {
        return new ReconRunView(
                row.getId(), row.getKind(), row.getBizDate(), row.getStatus(), row.getStartedAt(), row.getFinishedAt());
    }

    private static ReconItemView itemView(ReconciliationItemRow row) {
        return new ReconItemView(
                row.getId(),
                row.getRunId(),
                row.getKind(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getChannelId(),
                row.getLocalMicros(),
                row.getExternalMicros(),
                row.getDiffMicros(),
                row.getType(),
                row.getStatus(),
                row.getResolvedBy(),
                row.getNote(),
                row.getCreatedAt(),
                row.getResolvedAt());
    }

    public record Page<T>(List<T> items, Long nextBeforeId) {}

    public record RunResponse(String kind, LocalDate bizDate, Integer checked, int created) {}

    /** OPS-NEW-3: admin-owned view of a reconciliation run. */
    public record ReconRunView(
            Long id, String kind, LocalDate bizDate, String status, Instant startedAt, Instant finishedAt) {}

    /** OPS-NEW-3: admin-owned view of a reconciliation diff item. */
    public record ReconItemView(
            Long id,
            Long runId,
            String kind,
            String requestId,
            String orderNo,
            Long channelId,
            long localMicros,
            long externalMicros,
            long diffMicros,
            String type,
            String status,
            Long resolvedBy,
            String note,
            Instant createdAt,
            Instant resolvedAt) {}
}
