package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import com.bookfriend.gateway.reconciliation.model.LedgerGroupSumRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationRunRow;
import com.bookfriend.gateway.reconciliation.model.SettledRequestCheckRow;
import com.bookfriend.gateway.reconciliation.model.StuckHoldRow;
import com.bookfriend.gateway.reconciliation.model.WalletCheckRow;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Daily reconciliation for {@code USAGE} (settled request vs hold/ledger) and {@code LEDGER}
 * (wallet cache vs ledger sums, open holds, entry-group balance). Diffs are appended as OPEN
 * items and never mutate requests, orders, wallets or ledger entries; reruns are idempotent per
 * run/type/reference/note. {@code PAYMENT} runs are dispatched by the ops layer.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    public static final String KIND_USAGE = "USAGE";
    public static final String KIND_LEDGER = "LEDGER";
    public static final String KIND_PAYMENT = "PAYMENT";
    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_RESOLVED = "RESOLVED";
    public static final String STATUS_IGNORED = "IGNORED";
    private static final Set<String> KINDS = Set.of(KIND_USAGE, KIND_LEDGER, KIND_PAYMENT);
    private static final Set<String> ITEM_STATUSES = Set.of(STATUS_OPEN, STATUS_RESOLVED, STATUS_IGNORED);
    private static final int NOTE_MAX = 255;
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final ReconciliationMapper reconciliationMapper;
    private final BusinessCalendar calendar;
    private final GatewayMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ReconciliationService(
            ReconciliationMapper reconciliationMapper,
            BusinessCalendar calendar,
            GatewayMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.reconciliationMapper = reconciliationMapper;
        this.calendar = calendar;
        this.metrics = metrics;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    /** Runs USAGE + LEDGER reconciliation for one business date. */
    public List<RunResult> runDailyFor(LocalDate bizDate) {
        return List.of(runUsage(bizDate), runLedger(bizDate));
    }

    /** Reconciles settled chat requests of the business day against holds and consumption entries. */
    public RunResult runUsage(LocalDate bizDate) {
        return execute(KIND_USAGE, bizDate, () -> doRunUsage(bizDate));
    }

    /** Reconciles wallets against ledger account sums / open holds and checks ledger group balance. */
    public RunResult runLedger(LocalDate bizDate) {
        return execute(KIND_LEDGER, bizDate, () -> doRunLedger(bizDate));
    }

    /** OPS-14: keyset-paginated run list (id descending) with an explicit page shape. */
    public Page<ReconciliationRunRow> listRuns(String kind, LocalDate bizDate, Long beforeId, Integer limit) {
        String safeKind = kind == null || kind.isBlank() ? null : requireKind(kind);
        int size = normalizeLimit(limit);
        List<ReconciliationRunRow> rows = reconciliationMapper.selectRuns(safeKind, bizDate, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<ReconciliationRunRow> page = hasMore ? rows.subList(0, size) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page<>(page, next);
    }

    /** OPS-14: keyset-paginated diff list; queries {@code size + 1} to compute {@code nextBeforeId}. */
    public Page<ReconciliationItemRow> listItems(
            String kind,
            String status,
            String type,
            String requestId,
            String orderNo,
            Long runId,
            Long beforeId,
            Integer limit) {
        String safeKind = kind == null || kind.isBlank() ? null : requireKind(kind);
        String safeStatus = status == null || status.isBlank() ? null : requireStatus(status);
        int size = normalizeLimit(limit);
        List<ReconciliationItemRow> rows = reconciliationMapper.selectItems(
                safeKind,
                safeStatus,
                blankToNull(type),
                blankToNull(requestId),
                blankToNull(orderNo),
                runId,
                beforeId,
                size + 1);
        boolean hasMore = rows.size() > size;
        List<ReconciliationItemRow> page = hasMore ? rows.subList(0, size) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page<>(page, next);
    }

    /** OPS-14: keyset page shape shared by run and item listings. */
    public record Page<T>(List<T> items, Long nextBeforeId) {}

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** Read-only status probe used by ops adjustment before resolving an item. */
    public boolean isItemOpen(long itemId) {
        ReconciliationItemRow item = getItem(itemId);
        return STATUS_OPEN.equals(item.getStatus());
    }

    public ReconciliationItemRow getItem(long itemId) {
        ReconciliationItemRow item = reconciliationMapper.selectItemById(itemId);
        if (item == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "对账差异不存在");
        }
        return item;
    }

    /** Confirms or ignores one OPEN diff item; the resolution note is mandatory and audited. */
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('OPS')")
    @Transactional(rollbackFor = Exception.class)
    @AuditLog(action = "RECON_ITEM_RESOLVE", targetType = "RECON_ITEM", targetId = "#p1")
    public ReconciliationItemRow resolveItem(long operatorId, long itemId, String action, String note) {
        String targetStatus;
        if ("CONFIRM".equals(action)) {
            targetStatus = STATUS_RESOLVED;
        } else if ("IGNORE".equals(action)) {
            targetStatus = STATUS_IGNORED;
        } else {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "action 仅支持 CONFIRM 或 IGNORE");
        }
        String cleanNote = requireNote(note);
        ReconciliationItemRow item = getItem(itemId);
        if (!STATUS_OPEN.equals(item.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "该差异已处置");
        }
        markResolvedInTx(itemId, targetStatus, operatorId, cleanNote);
        return getItem(itemId);
    }

    /**
     * Marks an OPEN item resolved inside the caller's transaction (used by wallet-adjustment
     * linking). Returns the updated row or throws when the item is missing / already handled.
     */
    public ReconciliationItemRow markResolvedInTx(long itemId, String status, long resolvedBy, String resolutionNote) {
        if (!STATUS_RESOLVED.equals(status) && !STATUS_IGNORED.equals(status)) {
            throw new IllegalArgumentException("unsupported resolution status: " + status);
        }
        ReconciliationItemRow item = getItem(itemId);
        if (!STATUS_OPEN.equals(item.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "该差异已处置");
        }
        String combined = appendResolutionNote(item.getNote(), resolutionNote);
        int updated = reconciliationMapper.resolveItem(itemId, status, resolvedBy, combined, clock.instant());
        if (updated != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "该差异已处置");
        }
        metrics.reconItemResolved(item.getKind(), status);
        log.info(
                "reconciliation item resolved",
                StructuredArguments.kv("event", "recon_item_resolved"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("itemId", itemId),
                StructuredArguments.kv("kind", item.getKind()),
                StructuredArguments.kv("itemType", item.getType()),
                StructuredArguments.kv("status", status),
                StructuredArguments.kv("resolvedBy", resolvedBy));
        return getItem(itemId);
    }

    private RunResult execute(String kind, LocalDate bizDate, java.util.function.Supplier<RunResult> body) {
        long startedNanos = System.nanoTime();
        log.info(
                "reconciliation run started",
                StructuredArguments.kv("event", "recon_run_started"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("kind", kind),
                StructuredArguments.kv("bizDate", bizDate.toString()));
        RunResult result = transactionTemplate.execute(status -> body.get());
        if (result == null) {
            throw new IllegalStateException("reconciliation run returned no result");
        }
        metrics.reconRun(kind, "COMPLETED");
        log.info(
                "reconciliation run completed",
                StructuredArguments.kv("event", "recon_run_completed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("kind", kind),
                StructuredArguments.kv("bizDate", bizDate.toString()),
                StructuredArguments.kv("checked", result.checked()),
                StructuredArguments.kv("diffCount", result.created()),
                StructuredArguments.kv("durationMs", (System.nanoTime() - startedNanos) / 1_000_000L));
        return result;
    }

    private RunResult doRunUsage(LocalDate bizDate) {
        Instant now = clock.instant();
        long runId = ensureRun(KIND_USAGE, bizDate, now);
        Instant from = calendar.startOfDay(bizDate);
        Instant to = calendar.endOfDay(bizDate);
        int checked = 0;
        int created = 0;
        for (SettledRequestCheckRow row : reconciliationMapper.selectSettledRequestChecks(from, to)) {
            checked++;
            long cost = row.getCostMicros() == null ? 0L : row.getCostMicros();
            long ledgerCost = -row.getLedgerMicros();
            if (cost != ledgerCost) {
                created += record(
                        runId,
                        KIND_USAGE,
                        row.getRequestId(),
                        null,
                        cost,
                        ledgerCost,
                        "REQUEST_LEDGER_MISMATCH",
                        "userId=" + row.getUserId() + "; cost=" + cost + "; ledgerCost=" + ledgerCost,
                        now);
            }
            if (!"SETTLED".equals(row.getHoldStatus())) {
                created += record(
                        runId,
                        KIND_USAGE,
                        row.getRequestId(),
                        null,
                        cost,
                        0L,
                        "HOLD_SETTLE_MISMATCH",
                        "userId=" + row.getUserId() + "; holdStatus=" + row.getHoldStatus(),
                        now);
            }
        }
        for (StuckHoldRow hold : reconciliationMapper.selectStuckHolds(from, to, to)) {
            checked++;
            created += record(
                    runId,
                    KIND_USAGE,
                    hold.getRequestId(),
                    null,
                    hold.getHeldMicros(),
                    0L,
                    "STUCK_HELD",
                    "userId=" + hold.getUserId() + "; holdStatus=HELD; expiresBefore=" + to,
                    now);
        }
        reconciliationMapper.updateRunStatus(runId, "COMPLETED", clock.instant());
        return new RunResult(KIND_USAGE, bizDate, checked, created);
    }

    private RunResult doRunLedger(LocalDate bizDate) {
        Instant now = clock.instant();
        long runId = ensureRun(KIND_LEDGER, bizDate, now);
        int checked = 0;
        int created = 0;
        for (WalletCheckRow wallet : reconciliationMapper.selectWalletChecks()) {
            checked++;
            long userId = wallet.getUserId();
            if (wallet.getSubBalanceMicros() != wallet.getSubLedger()) {
                created += record(
                        runId,
                        KIND_LEDGER,
                        null,
                        null,
                        wallet.getSubBalanceMicros(),
                        wallet.getSubLedger(),
                        "WALLET_LEDGER_MISMATCH",
                        "userId=" + userId + "; bucket=SUBSCRIPTION",
                        now);
            }
            if (wallet.getPackBalanceMicros() != wallet.getPackLedger()) {
                created += record(
                        runId,
                        KIND_LEDGER,
                        null,
                        null,
                        wallet.getPackBalanceMicros(),
                        wallet.getPackLedger(),
                        "WALLET_LEDGER_MISMATCH",
                        "userId=" + userId + "; bucket=PACK",
                        now);
            }
            if (wallet.getSubHeldMicros() != wallet.getSubOpenHeld()) {
                created += record(
                        runId,
                        KIND_LEDGER,
                        null,
                        null,
                        wallet.getSubHeldMicros(),
                        wallet.getSubOpenHeld(),
                        "WALLET_HOLD_MISMATCH",
                        "userId=" + userId + "; bucket=SUBSCRIPTION",
                        now);
            }
            if (wallet.getPackHeldMicros() != wallet.getPackOpenHeld()) {
                created += record(
                        runId,
                        KIND_LEDGER,
                        null,
                        null,
                        wallet.getPackHeldMicros(),
                        wallet.getPackOpenHeld(),
                        "WALLET_HOLD_MISMATCH",
                        "userId=" + userId + "; bucket=PACK",
                        now);
            }
        }
        for (LedgerGroupSumRow group : reconciliationMapper.selectUnbalancedGroups()) {
            checked++;
            created += record(
                    runId,
                    KIND_LEDGER,
                    null,
                    null,
                    group.getTotalMicros(),
                    0L,
                    "LEDGER_GROUP_IMBALANCED",
                    "entryGroup=" + group.getEntryGroup(),
                    now);
        }
        reconciliationMapper.updateRunStatus(runId, "COMPLETED", clock.instant());
        return new RunResult(KIND_LEDGER, bizDate, checked, created);
    }

    private long ensureRun(String kind, LocalDate bizDate, Instant now) {
        reconciliationMapper.ensureRun(kind, bizDate, "RUNNING", now);
        Long runId = reconciliationMapper.selectRunId(kind, bizDate);
        if (runId == null) {
            throw new IllegalStateException("reconciliation run missing after ensureRun: " + kind + "/" + bizDate);
        }
        return runId;
    }

    private int record(
            long runId,
            String kind,
            String requestId,
            String orderNo,
            long localMicros,
            long externalMicros,
            String type,
            String note,
            Instant now) {
        String safeNote = truncate(note, NOTE_MAX);
        String dedupeKey = Tokens.sha256Hex(runId + "|" + type + "|" + (requestId == null ? "" : requestId) + "|"
                + (orderNo == null ? "" : orderNo) + "|" + (safeNote == null ? "" : safeNote));
        if (reconciliationMapper.countItemByDedupe(runId, dedupeKey) > 0) {
            return 0;
        }
        long diffMicros = localMicros - externalMicros;
        reconciliationMapper.insertItem(
                runId,
                kind,
                requestId,
                orderNo,
                localMicros,
                externalMicros,
                diffMicros,
                type,
                STATUS_OPEN,
                safeNote,
                now,
                dedupeKey);
        metrics.reconDiffOpen(kind, type);
        log.warn(
                "reconciliation diff created",
                StructuredArguments.kv("event", "recon_diff_created"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("kind", kind),
                StructuredArguments.kv("itemType", type),
                StructuredArguments.kv("ref", requestId != null ? requestId : orderNo),
                StructuredArguments.kv("diffMicros", diffMicros));
        return 1;
    }

    private static String requireKind(String kind) {
        if (!KINDS.contains(kind)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "kind 仅支持 USAGE、LEDGER 或 PAYMENT");
        }
        return kind;
    }

    private static String requireStatus(String status) {
        if (!ITEM_STATUSES.contains(status)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "status 仅支持 OPEN、RESOLVED 或 IGNORED");
        }
        return status;
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 必须在 1 到 " + MAX_LIMIT + " 之间");
        }
        return limit;
    }

    private static String requireNote(String note) {
        if (note == null || note.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "处置说明不能为空");
        }
        String trimmed = note.trim();
        if (trimmed.length() > NOTE_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "处置说明不能超过 " + NOTE_MAX + " 字");
        }
        return trimmed;
    }

    private static String appendResolutionNote(String original, String resolution) {
        String suffix = " | resolution=" + (resolution == null ? "" : resolution.trim());
        int maxOriginal = Math.max(0, NOTE_MAX - suffix.length());
        String base = original == null ? "" : original;
        if (base.length() > maxOriginal) {
            base = base.substring(0, maxOriginal);
        }
        return base + suffix;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** Outcome of one reconciliation run: number of checks and newly created OPEN diff items. */
    public record RunResult(String kind, LocalDate bizDate, int checked, int created) {}
}
