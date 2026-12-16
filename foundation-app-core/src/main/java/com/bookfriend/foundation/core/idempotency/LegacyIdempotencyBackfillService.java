package com.bookfriend.foundation.core.idempotency;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class LegacyIdempotencyBackfillService {

    private static final String UPDATE_ORDER = "UPDATE ord_orders SET request_hash = ? WHERE id = ? AND request_hash IS NULL";
    private static final String UPDATE_REFUND = "UPDATE pay_refunds SET request_hash = ? WHERE id = ? AND request_hash IS NULL";

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final LegacyIdempotencyMonitor monitor;

    public LegacyIdempotencyBackfillService(JdbcTemplate jdbc, AuditService audit,
                                            LegacyIdempotencyMonitor monitor) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.monitor = monitor;
    }

    public Plan plan() {
        List<Action> actions = new ArrayList<>();
        List<Ambiguous> ambiguous = new ArrayList<>();
        planOrders(actions, ambiguous);
        planRefunds(actions, ambiguous);
        planAmbiguous("pay_payments", "payments", """
                SELECT id, user_id, idempotency_key FROM pay_payments
                WHERE request_hash IS NULL ORDER BY id
                """, "pay vs createIntent tag cannot be reconstructed from stored fields",
                ambiguous);
        planAmbiguous("qt_reservations", "reservations", """
                SELECT id, user_id, idempotency_key FROM qt_reservations
                WHERE request_hash IS NULL ORDER BY id
                """, "estimate/provider/model/prompt/max-output inputs are not all stored",
                ambiguous);
        planAmbiguous("qt_usages", "usages", """
                SELECT id, COALESCE(user_id, 0) AS user_id, idempotency_key FROM qt_usages
                WHERE request_hash IS NULL ORDER BY id
                """, "provider/model command inputs are not reconstructable from usage columns",
                ambiguous);
        return new Plan(List.copyOf(actions), List.copyOf(ambiguous));
    }

    public ApplyResult apply(Plan plan) {
        int updated = 0;
        int skipped = 0;
        for (Action action : plan.actions()) {
            String sql = switch (action.table()) {
                case "ord_orders" -> UPDATE_ORDER;
                case "pay_refunds" -> UPDATE_REFUND;
                default -> throw new IllegalArgumentException("unsupported table: " + action.table());
            };
            int rows = jdbc.update(sql, action.hash(), action.id());
            if (rows > 0) {
                updated++;
                audit.append("SYSTEM", 0, "LEGACY_IDEMPOTENCY_BACKFILL", action.table(),
                        action.id(), "{\"rule\":\"" + action.rule() + "\",\"idempotencyKey\":\""
                                + escape(action.idempotencyKey()) + "\"}");
            } else {
                skipped++;
            }
        }
        monitor.refresh();
        return new ApplyResult(plan.actions().size(), updated, skipped, plan.ambiguous());
    }

    private void planOrders(List<Action> actions, List<Ambiguous> ambiguous) {
        jdbc.query("""
                SELECT o.id, o.user_id, o.idempotency_key, o.product_id, o.quantity,
                       o.amount_cents, o.expires_at,
                       (SELECT COUNT(*) FROM ord_order_items oi WHERE oi.order_id = o.id) AS item_count,
                       (SELECT COUNT(*) FROM fs_allocations fa WHERE fa.order_id = o.id) AS allocation_count
                FROM ord_orders o
                WHERE o.request_hash IS NULL
                ORDER BY o.id
                """, result -> {
            long id = result.getLong("id");
            long userId = result.getLong("user_id");
            String key = result.getString("idempotency_key");
            int itemCount = result.getInt("item_count");
            long productId = result.getLong("product_id");
            int quantity = result.getInt("quantity");
            long amountCents = result.getLong("amount_cents");
            LocalDateTime expiresAt = result.getObject("expires_at", LocalDateTime.class);
            int allocationCount = result.getInt("allocation_count");
            if (itemCount != 1) {
                ambiguous.add(new Ambiguous("ord_orders", id, userId, key,
                        "order item count=" + itemCount + " (need exactly 1)"));
                return;
            }
            String expiresText = expiresAt == null ? null : expiresAt.toString();
            if (allocationCount > 0) {
                actions.add(new Action("ord_orders", id, userId, key,
                        RequestFingerprint.of("order", productId, quantity, amountCents, expiresText),
                        "order.flashsale"));
            } else if (expiresAt == null) {
                actions.add(new Action("ord_orders", id, userId, key,
                        RequestFingerprint.of("order", productId, quantity, null, null),
                        "order.normal"));
            } else {
                ambiguous.add(new Ambiguous("ord_orders", id, userId, key,
                        "expires_at set without flashsale allocation"));
            }
        });
    }

    private void planRefunds(List<Action> actions, List<Ambiguous> ambiguous) {
        jdbc.query("""
                SELECT r.id, r.user_id, r.idempotency_key, r.order_id, r.payment_id,
                       r.amount_cents, r.reason, p.payment_no
                FROM pay_refunds r
                LEFT JOIN pay_payments p ON p.id = r.payment_id
                WHERE r.request_hash IS NULL
                ORDER BY r.id
                """, result -> {
            long id = result.getLong("id");
            long userId = result.getLong("user_id");
            String key = result.getString("idempotency_key");
            long orderId = result.getLong("order_id");
            long amountCents = result.getLong("amount_cents");
            String reason = result.getString("reason");
            String paymentNo = result.getString("payment_no");
            if (key != null && key.startsWith("late-refund:")) {
                if (paymentNo == null) {
                    ambiguous.add(new Ambiguous("pay_refunds", id, userId, key,
                            "late-refund payment not found"));
                    return;
                }
                actions.add(new Action("pay_refunds", id, userId, key,
                        RequestFingerprint.of("late-refund", paymentNo, amountCents),
                        "refund.late"));
                return;
            }
            actions.add(new Action("pay_refunds", id, userId, key,
                    RequestFingerprint.of("refund", orderId, amountCents,
                            reason == null ? "" : reason),
                    "refund.regular"));
        });
    }

    private void planAmbiguous(String table, String resource, String sql, String reason,
                               List<Ambiguous> ambiguous) {
        jdbc.query(sql, result -> {
            ambiguous.add(new Ambiguous(table, result.getLong("id"), result.getLong("user_id"),
                    result.getString("idempotency_key"), reason));
        });
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public record Action(String table, long id, long userId, String idempotencyKey, String hash,
                         String rule) {
    }

    public record Ambiguous(String table, long id, long userId, String idempotencyKey,
                            String reason) {
    }

    public record Plan(List<Action> actions, List<Ambiguous> ambiguous) {
    }

    public record ApplyResult(int planned, int updated, int skipped, List<Ambiguous> ambiguous) {
    }
}
