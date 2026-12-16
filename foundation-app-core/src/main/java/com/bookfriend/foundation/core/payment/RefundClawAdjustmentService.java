package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RefundClawAdjustmentService {

    private static final Logger log = LoggerFactory.getLogger(RefundClawAdjustmentService.class);

    public static final String OVER_CLAW = "OVER_CLAW_CREDIT_BACK";
    public static final String UNDER_CLAW = "UNDER_CLAW_MANUAL";
    private static final String DIFF_SQL = """
            SELECT * FROM (
                SELECT o.id AS order_id, o.user_id AS user_id, o.status AS order_status,
                       o.amount_cents AS amount_cents,
                       oi.token_amount * o.quantity AS credits_issued,
                       l.id AS lot_id, l.granted_credits, l.consumed_credits,
                       l.refunded_credits AS actual_clawed,
                       p.id AS payment_id, p.payment_no,
                       COALESCE(p.refunded_cents, 0) AS refunded_cents,
                       CEIL(COALESCE(p.refunded_cents, 0) * COALESCE(oi.token_amount, 0) * o.quantity
                            / o.amount_cents) AS expected_clawed
                FROM ord_orders o
                JOIN wlt_credit_lots l ON l.source_order_id = o.id
                JOIN ord_order_items oi ON oi.order_id = o.id
                LEFT JOIN pay_payments p
                  ON p.order_id = o.id AND p.status = 'SUCCEEDED'
                 AND p.id = (
                     SELECT MIN(p2.id) FROM pay_payments p2
                     WHERE p2.order_id = o.id AND p2.status = 'SUCCEEDED'
                 )
                WHERE o.amount_cents > 0
            ) d WHERE d.actual_clawed <> d.expected_clawed
            """;

    private final JdbcTemplate jdbc;
    private final WalletService wallet;
    private final AuditService audit;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final AtomicLong driftOrders = new AtomicLong();
    private final AtomicLong driftCredits = new AtomicLong();
    private final AtomicLong overClawOrders = new AtomicLong();
    private final AtomicLong underClawOrders = new AtomicLong();

    public RefundClawAdjustmentService(JdbcTemplate jdbc, WalletService wallet, AuditService audit,
                                       MeterRegistry metrics, Clock clock,
                                       PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.wallet = wallet;
        this.audit = audit;
        this.metrics = metrics;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        Gauge.builder("refund_claw_drift_orders", driftOrders, AtomicLong::get)
                .description("Orders with refund claw drift").register(metrics);
        Gauge.builder("refund_claw_drift_credits", driftCredits, AtomicLong::get)
                .description("Absolute refund claw drift credits").register(metrics);
        Gauge.builder("refund_claw_over_claw_orders", overClawOrders, AtomicLong::get)
                .description("Orders with over-clawed refund credits").register(metrics);
        Gauge.builder("refund_claw_under_claw_orders", underClawOrders, AtomicLong::get)
                .description("Orders with under-clawed refund credits").register(metrics);
    }

    public Differences differences() {
        List<Difference> rows = jdbc.query(DIFF_SQL + " ORDER BY d.order_id", (rs, rowNum) ->
                new Difference(rs.getLong("order_id"), rs.getLong("user_id"),
                        rs.getString("order_status"), rs.getLong("amount_cents"),
                        rs.getLong("credits_issued"), rs.getLong("granted_credits"),
                        rs.getLong("consumed_credits"), rs.getLong("actual_clawed"),
                        rs.getLong("expected_clawed"),
                        rs.getObject("payment_id") == null ? null : rs.getLong("payment_id"),
                        rs.getString("payment_no"), rs.getLong("refunded_cents"),
                        rs.getLong("lot_id")));
        long over = rows.stream().filter(row -> row.diffCredits() > 0).count();
        long under = rows.stream().filter(row -> row.diffCredits() < 0).count();
        long overCredits = rows.stream().filter(row -> row.diffCredits() > 0)
                .mapToLong(Difference::diffCredits).sum();
        long underCredits = rows.stream().filter(row -> row.diffCredits() < 0)
                .mapToLong(row -> -row.diffCredits()).sum();
        driftOrders.set(rows.size());
        driftCredits.set(overCredits + underCredits);
        overClawOrders.set(over);
        underClawOrders.set(under);
        return new Differences(List.copyOf(rows), (int) over, (int) under, overCredits, underCredits);
    }

    public AdjustmentPlan dryRun(String batchKey, List<Long> orderIds) {
        String key = validateBatchKey(batchKey);
        Set<Long> requested = normalizeOrderIds(orderIds);
        List<AdjustmentRow> existing = rowsByBatch(key);
        if (!existing.isEmpty()) {
            ensureSameOrders(key, existing, requested);
            return planFromRows(key, existing, true);
        }
        List<Difference> targets = selectTargets(requested);
        List<Item> items = new ArrayList<>();
        for (Difference target : targets) {
            items.add(plannedItem(key, target));
        }
        return new AdjustmentPlan(key, false, items,
                items.stream().filter(item -> OVER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum(),
                items.stream().filter(item -> UNDER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum(),
                "dry-run: no rows written");
    }

    public ApplyResult apply(String batchKey, List<Long> orderIds) {
        String key = validateBatchKey(batchKey);
        Set<Long> requested = normalizeOrderIds(orderIds);
        List<AdjustmentRow> existing = rowsByBatch(key);
        if (!existing.isEmpty()) {
            ensureSameOrders(key, existing, requested);
            return resultFromRows(key, existing, true);
        }
        List<Difference> targets = selectTargets(requested);
        List<Item> items = new ArrayList<>();
        int applied = 0;
        int skipped = 0;
        for (Difference target : targets) {
            Item item;
            try {
                item = transaction.execute(status -> applyOne(key, target));
            } catch (DuplicateKeyException raced) {
                AdjustmentRow row = rowByBatchOrder(key, target.orderId());
                item = row == null ? skippedItem(target, "batch_race") : itemFromRow(row);
                skipped++;
                items.add(item);
                continue;
            }
            if (item == null) {
                item = skippedItem(target, "no_drift");
            }
            items.add(item);
            if ("APPLIED".equals(item.status())) {
                applied++;
                metrics.counter("refund_claw_adjustments_total", "kind", item.kind(), "result", "applied")
                        .increment();
                if (OVER_CLAW.equals(item.kind())) {
                    metrics.counter("refund_claw_adjusted_credits_total", "kind", OVER_CLAW)
                            .increment(item.credits());
                }
            } else {
                skipped++;
                metrics.counter("refund_claw_adjustments_total", "kind", item.kind(), "result",
                        "manual").increment();
            }
        }
        differences();
        return new ApplyResult(key, false, applied, skipped, List.copyOf(items),
                items.stream().filter(item -> OVER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum(),
                items.stream().filter(item -> UNDER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum());
    }

    public List<AdjustmentRow> listAdjustments(String batchKey) {
        if (batchKey == null || batchKey.isBlank()) {
            return jdbc.query("SELECT * FROM wlt_claw_adjustments ORDER BY id DESC LIMIT 200",
                    (rs, rowNum) -> mapRow(rs));
        }
        return rowsByBatch(validateBatchKey(batchKey));
    }

    @Scheduled(cron = "${bookfriend.refund-claw.drift-cron:0 15 2 * * *}")
    public void refreshDrift() {
        try {
            differences();
        } catch (RuntimeException error) {
            log.warn("refund claw drift refresh failed: {}", error.getClass().getSimpleName());
        }
    }

    private Item applyOne(String batchKey, Difference target) {
        jdbc.queryForObject("SELECT id FROM ord_orders WHERE id = ? FOR UPDATE", Long.class,
                target.orderId());
        Difference current = findDifference(target.orderId());
        if (current == null) {
            return skippedItem(target, "no_drift");
        }
        AdjustmentRow existing = rowByBatchOrder(batchKey, current.orderId());
        if (existing != null) {
            return itemFromRow(existing);
        }
        boolean over = current.diffCredits() > 0;
        if (!over && hasPendingManual(current.orderId())) {
            return skippedItem(current, "manual_pending");
        }
        long credits = Math.abs(current.diffCredits());
        LocalDateTime now = LocalDateTime.now(clock);
        long beforeAvailable = available(current.userId());
        String before = snapshot(current, beforeAvailable);
        if (over) {
            jdbc.update("""
                    INSERT INTO wlt_claw_adjustments
                        (batch_key, order_id, payment_id, user_id, kind, status, credits,
                         actual_clawed_credits, expected_clawed_credits, reason, ledger_key,
                         before_snapshot, after_snapshot, created_at, applied_at)
                    VALUES (?, ?, ?, ?, ?, 'APPLIED', ?, ?, ?, ?, ?, ?, NULL, ?, NULL)
                    """, batchKey, current.orderId(), current.paymentId(), current.userId(), OVER_CLAW,
                    credits, current.actualClawedCredits(), current.expectedClawedCredits(),
                    "多回收 credits，回补账户可用额度并冲减 lot.refunded_credits",
                    "clawadjust:" + batchKey + ":" + current.orderId(), before, now);
            long adjustmentId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            long credited = wallet.creditBackOverClaw(current.userId(), current.orderId(), batchKey,
                    credits, now);
            if (credited <= 0) {
                throw new IllegalStateException("claw adjustment ledger already exists: batch="
                        + batchKey + " order=" + current.orderId());
            }
            Difference after = current.withActualClawed(current.actualClawedCredits() - credits);
            String afterSnapshot = snapshot(after, beforeAvailable + credits);
            jdbc.update("""
                    UPDATE wlt_claw_adjustments SET after_snapshot = ?, applied_at = ? WHERE id = ?
                    """, afterSnapshot, now, adjustmentId);
            audit.append("SYSTEM", 0, "REFUND_CLAW_ADJUST", "order", current.orderId(),
                    "{\"batchKey\":\"" + batchKey + "\",\"kind\":\"" + OVER_CLAW
                            + "\",\"credits\":" + credits + "}");
            return new Item(current.orderId(), current.userId(), OVER_CLAW, credits, "APPLIED",
                    false, false, adjustmentId, "over-claw credits returned to user");
        }
        jdbc.update("""
                INSERT INTO wlt_claw_adjustments
                    (batch_key, order_id, payment_id, user_id, kind, status, credits,
                     actual_clawed_credits, expected_clawed_credits, reason, ledger_key,
                     before_snapshot, after_snapshot, created_at, applied_at)
                VALUES (?, ?, ?, ?, ?, 'PENDING_MANUAL', ?, ?, ?, ?, NULL, ?, NULL, ?, NULL)
                """, batchKey, current.orderId(), current.paymentId(), current.userId(), UNDER_CLAW,
                credits, current.actualClawedCredits(), current.expectedClawedCredits(),
                "少回收 credits，禁止自动扣用户余额，转人工追偿/后续退款抵扣清单", before, now);
        long adjustmentId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        audit.append("SYSTEM", 0, "REFUND_CLAW_ADJUST", "order", current.orderId(),
                "{\"batchKey\":\"" + batchKey + "\",\"kind\":\"" + UNDER_CLAW
                        + "\",\"credits\":" + credits + ",\"status\":\"PENDING_MANUAL\"}");
        return new Item(current.orderId(), current.userId(), UNDER_CLAW, credits,
                "PENDING_MANUAL", false, true, adjustmentId, "manual recovery required");
    }

    private Item plannedItem(String batchKey, Difference target) {
        boolean over = target.diffCredits() > 0;
        boolean manualPending = !over && hasPendingManual(target.orderId());
        return new Item(target.orderId(), target.userId(), over ? OVER_CLAW : UNDER_CLAW,
                Math.abs(target.diffCredits()), over ? "PLANNED_APPLIED" : "PLANNED_MANUAL",
                false, manualPending, null, over ? "over-claw credits" : "under-claw manual");
    }

    private Difference findDifference(long orderId) {
        List<Difference> rows = jdbc.query(DIFF_SQL + " AND d.order_id = ?", (rs, rowNum) ->
                new Difference(rs.getLong("order_id"), rs.getLong("user_id"),
                        rs.getString("order_status"), rs.getLong("amount_cents"),
                        rs.getLong("credits_issued"), rs.getLong("granted_credits"),
                        rs.getLong("consumed_credits"), rs.getLong("actual_clawed"),
                        rs.getLong("expected_clawed"),
                        rs.getObject("payment_id") == null ? null : rs.getLong("payment_id"),
                        rs.getString("payment_no"), rs.getLong("refunded_cents"),
                        rs.getLong("lot_id")), orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean hasPendingManual(long orderId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM wlt_claw_adjustments
                WHERE order_id = ? AND status = 'PENDING_MANUAL'
                """, Long.class, orderId) > 0;
    }

    private List<Difference> selectTargets(Set<Long> requested) {
        Map<Long, Difference> byOrder = new LinkedHashMap<>();
        for (Difference row : differences().rows()) {
            byOrder.put(row.orderId(), row);
        }
        List<Difference> targets = new ArrayList<>();
        if (requested == null) {
            targets.addAll(byOrder.values());
            targets.sort(Comparator.comparingLong(Difference::orderId));
            return targets;
        }
        for (Long orderId : requested) {
            Difference row = byOrder.get(orderId);
            if (row == null) {
                throw new IllegalArgumentException("no refund-claw drift for order " + orderId);
            }
            targets.add(row);
        }
        return targets;
    }

    private AdjustmentPlan planFromRows(String key, List<AdjustmentRow> existing, boolean existingBatch) {
        List<Item> items = existing.stream().map(this::itemFromRow).toList();
        return new AdjustmentPlan(key, existingBatch, items,
                items.stream().filter(item -> OVER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum(),
                items.stream().filter(item -> UNDER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum(),
                "batch already applied; replay is idempotent");
    }

    private ApplyResult resultFromRows(String key, List<AdjustmentRow> existing, boolean idempotent) {
        List<Item> items = existing.stream().map(this::itemFromRow).toList();
        return new ApplyResult(key, idempotent, 0, existing.size(), items,
                items.stream().filter(item -> OVER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum(),
                items.stream().filter(item -> UNDER_CLAW.equals(item.kind())).mapToLong(Item::credits).sum());
    }

    private void ensureSameOrders(String key, List<AdjustmentRow> existing, Set<Long> requested) {
        if (requested == null) {
            return;
        }
        Set<Long> existingOrders = new LinkedHashSet<>();
        for (AdjustmentRow row : existing) {
            existingOrders.add(row.orderId());
        }
        if (!existingOrders.equals(requested)) {
            throw new BatchConflictException("batchKey already used for different orders: " + key);
        }
    }

    private List<AdjustmentRow> rowsByBatch(String batchKey) {
        return jdbc.query("SELECT * FROM wlt_claw_adjustments WHERE batch_key = ? ORDER BY order_id",
                (rs, rowNum) -> mapRow(rs), batchKey);
    }

    private AdjustmentRow rowByBatchOrder(String batchKey, long orderId) {
        List<AdjustmentRow> rows = jdbc.query("""
                SELECT * FROM wlt_claw_adjustments WHERE batch_key = ? AND order_id = ?
                """, (rs, rowNum) -> mapRow(rs), batchKey, orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private AdjustmentRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AdjustmentRow(rs.getLong("id"), rs.getString("batch_key"),
                rs.getLong("order_id"), rs.getObject("payment_id") == null ? null
                : rs.getLong("payment_id"), rs.getLong("user_id"), rs.getString("kind"),
                rs.getString("status"), rs.getLong("credits"),
                rs.getLong("actual_clawed_credits"), rs.getLong("expected_clawed_credits"),
                rs.getString("reason"), rs.getString("before_snapshot"),
                rs.getString("after_snapshot"), rs.getString("ledger_key"),
                rs.getObject("applied_at") == null ? null
                        : rs.getTimestamp("applied_at").toLocalDateTime(),
                rs.getTimestamp("created_at").toLocalDateTime());
    }

    private Item itemFromRow(AdjustmentRow row) {
        return new Item(row.orderId(), row.userId(), row.kind(), row.credits(), row.status(),
                true, "PENDING_MANUAL".equals(row.status()), row.id(), row.reason());
    }

    private Item skippedItem(Difference target, String reason) {
        return new Item(target.orderId(), target.userId(),
                target.diffCredits() > 0 ? OVER_CLAW : UNDER_CLAW,
                Math.abs(target.diffCredits()), "SKIPPED", false, false, null, reason);
    }

    private long available(long userId) {
        Long available = jdbc.queryForObject(
                "SELECT available_credits FROM wlt_accounts WHERE user_id = ?", Long.class, userId);
        return available == null ? 0 : available;
    }

    private static String snapshot(Difference row, long accountAvailable) {
        return "{\"accountAvailable\":" + accountAvailable + ",\"lotId\":" + row.lotId()
                + ",\"grantedCredits\":" + row.grantedCredits() + ",\"consumedCredits\":"
                + row.consumedCredits() + ",\"refundedCredits\":" + row.actualClawedCredits()
                + ",\"paymentId\":" + row.paymentId() + ",\"refundedCents\":" + row.refundedCents()
                + "}";
    }

    private static Set<Long> normalizeOrderIds(List<Long> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return null;
        }
        if (orderIds.size() > 500) {
            throw new IllegalArgumentException("too many orders in one batch (max 500)");
        }
        Set<Long> normalized = new LinkedHashSet<>();
        for (Long orderId : orderIds) {
            if (orderId == null || orderId <= 0) {
                throw new IllegalArgumentException("orderIds must contain positive ids");
            }
            normalized.add(orderId);
        }
        return normalized;
    }

    private static String validateBatchKey(String batchKey) {
        if (batchKey == null || batchKey.isBlank() || batchKey.length() > 128) {
            throw new IllegalArgumentException("batchKey is required and must be <=128 chars");
        }
        return batchKey.trim();
    }

    public record Difference(long orderId, long userId, String orderStatus, long amountCents,
                             long creditsIssued, long grantedCredits, long consumedCredits,
                             long actualClawedCredits, long expectedClawedCredits, Long paymentId,
                             String paymentNo, long refundedCents, long lotId) {

        public long diffCredits() {
            return actualClawedCredits - expectedClawedCredits;
        }

        public Difference withActualClawed(long newActualClawed) {
            return new Difference(orderId, userId, orderStatus, amountCents, creditsIssued,
                    grantedCredits, consumedCredits, newActualClawed, expectedClawedCredits,
                    paymentId, paymentNo, refundedCents, lotId);
        }
    }

    public record Differences(List<Difference> rows, int overClawOrders, int underClawOrders,
                              long totalOverClawCredits, long totalUnderClawCredits) {
    }

    public record Item(long orderId, long userId, String kind, long credits, String status,
                       boolean alreadyApplied, boolean manualPending, Long adjustmentId,
                       String reason) {
    }

    public record AdjustmentPlan(String batchKey, boolean existingBatch, List<Item> items,
                                 long totalOverClawCredits, long totalUnderClawCredits, String note) {
    }

    public record ApplyResult(String batchKey, boolean idempotent, int applied, int skipped,
                              List<Item> items, long totalOverClawCredits,
                              long totalUnderClawCredits) {
    }

    public record AdjustmentRow(long id, String batchKey, long orderId, Long paymentId,
                                long userId, String kind, String status, long credits,
                                long actualClawedCredits, long expectedClawedCredits,
                                String reason, String beforeSnapshot, String afterSnapshot,
                                String ledgerKey, LocalDateTime appliedAt,
                                LocalDateTime createdAt) {
    }

    public static class BatchConflictException extends RuntimeException {
        public BatchConflictException(String message) {
            super(message);
        }
    }
}
