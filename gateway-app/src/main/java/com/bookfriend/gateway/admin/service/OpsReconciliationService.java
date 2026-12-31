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
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;

/** Ops entrypoints for running reconciliations (USAGE/LEDGER/PAYMENT) and reading runs/items. */
@Service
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
        LocalDate targetDate =
                bizDate == null ? calendar.bizDate(clock.instant()).minusDays(1) : bizDate;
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

    public List<ReconciliationRunRow> listRuns(String kind, LocalDate bizDate) {
        return reconciliationService.listRuns(kind, bizDate);
    }

    public List<ReconciliationItemRow> listItems(
            String kind,
            String status,
            String type,
            String requestId,
            String orderNo,
            Long runId,
            Long beforeId,
            Integer limit) {
        return reconciliationService.listItems(kind, status, type, requestId, orderNo, runId, beforeId, limit);
    }

    public ReconciliationItemRow getItem(long itemId) {
        return reconciliationService.getItem(itemId);
    }

    public record RunResponse(String kind, LocalDate bizDate, Integer checked, int created) {}
}
