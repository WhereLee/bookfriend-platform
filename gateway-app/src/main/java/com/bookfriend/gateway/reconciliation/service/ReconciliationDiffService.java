package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records billing anomalies as explicit reconciliation diff items (OPEN). Runs in a REQUIRES_NEW
 * transaction so the diff survives rollback of the failed money mutation.
 */
@Service
public class ReconciliationDiffService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationDiffService.class);
    private static final String KIND_USAGE = "USAGE";
    private static final String KIND_PAYMENT = "PAYMENT";
    /** Diff type emitted when a renewal payment still completes after the reader cancelled. */
    public static final String TYPE_RENEWAL_AFTER_CANCEL = "RENEWAL_AFTER_CANCEL";

    private final ReconciliationMapper reconciliationMapper;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public ReconciliationDiffService(
            ReconciliationMapper reconciliationMapper, BusinessCalendar calendar, Clock clock) {
        this.reconciliationMapper = reconciliationMapper;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void recordLateUsage(String requestId, long userId, long costMicros, String note) {
        record("LATE_USAGE_UNSETTLED", requestId, costMicros, 0L, "userId=" + userId + "; " + note);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void recordSettleInvariantViolation(String requestId, long userId, long costMicros, String note) {
        record("SETTLE_INVARIANT_VIOLATION", requestId, costMicros, 0L, "userId=" + userId + "; " + note);
    }

    /**
     * Records an open PAYMENT diff for a renewal that settled after the reader cancelled auto-renew:
     * the money is with us and the period was extended, so ops must refund the unused period. The
     * item carries the order number and is idempotent per order (dedupe key).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public boolean recordRenewalAfterCancel(String orderNo, long userId, long amountFen, String note) {
        Instant now = clock.instant();
        LocalDate bizDate = calendar.bizDate(now);
        reconciliationMapper.ensureRun(KIND_PAYMENT, bizDate, "COMPLETED", now);
        Long runId = reconciliationMapper.selectRunId(KIND_PAYMENT, bizDate);
        if (runId == null) {
            throw new IllegalStateException("reconciliation run missing after ensureRun");
        }
        String dedupeKey = "renewal_after_cancel:" + orderNo;
        if (reconciliationMapper.countItemByDedupe(runId, dedupeKey) > 0) {
            return false;
        }
        long amountMicros = amountFen * 10_000L;
        reconciliationMapper.insertItem(
                runId,
                KIND_PAYMENT,
                null,
                orderNo,
                amountMicros,
                0L,
                amountMicros,
                TYPE_RENEWAL_AFTER_CANCEL,
                "OPEN",
                truncate("userId=" + userId + "; 取消自动续费后仍到账，待按未使用周期退款; " + note),
                now,
                dedupeKey);
        log.warn(
                "reconciliation diff created",
                StructuredArguments.kv("event", "recon_diff_created"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("kind", KIND_PAYMENT),
                StructuredArguments.kv("itemType", TYPE_RENEWAL_AFTER_CANCEL),
                StructuredArguments.kv("ref", orderNo),
                StructuredArguments.kv("diffMicros", amountMicros));
        return true;
    }

    private void record(String type, String requestId, long localMicros, long externalMicros, String note) {
        Instant now = clock.instant();
        LocalDate bizDate = calendar.bizDate(now);
        reconciliationMapper.ensureRun(KIND_USAGE, bizDate, "COMPLETED", now);
        Long runId = reconciliationMapper.selectRunId(KIND_USAGE, bizDate);
        if (runId == null) {
            throw new IllegalStateException("reconciliation run missing after ensureRun");
        }
        long diffMicros = localMicros - externalMicros;
        // PAY-15: USAGE diffs use the same stable dedupe key convention as PAYMENT diffs, so a
        // re-recorded late-usage / settle-invariant item in the same run is idempotent instead of
        // piling up duplicate OPEN rows.
        String dedupeKey = type + ":" + requestId;
        if (dedupeKey.length() > 64) {
            dedupeKey = dedupeKey.substring(0, 64);
        }
        if (reconciliationMapper.countItemByDedupe(runId, dedupeKey) > 0) {
            log.info(
                    "reconciliation diff deduplicated",
                    StructuredArguments.kv("event", "recon_diff_deduplicated"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("kind", KIND_USAGE),
                    StructuredArguments.kv("itemType", type),
                    StructuredArguments.kv("ref", requestId));
            return;
        }
        reconciliationMapper.insertItem(
                runId,
                KIND_USAGE,
                requestId,
                null,
                localMicros,
                externalMicros,
                diffMicros,
                type,
                "OPEN",
                truncate(note),
                now,
                dedupeKey);
        log.warn(
                "reconciliation diff created",
                StructuredArguments.kv("event", "recon_diff_created"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("kind", KIND_USAGE),
                StructuredArguments.kv("itemType", type),
                StructuredArguments.kv("ref", requestId),
                StructuredArguments.kv("diffMicros", diffMicros));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 255 ? value : value.substring(0, 255);
    }
}
