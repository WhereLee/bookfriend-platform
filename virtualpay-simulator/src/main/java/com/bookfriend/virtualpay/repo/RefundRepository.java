package com.bookfriend.virtualpay.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Data access for channel refunds ({@code vp_refund_trades}). */
@Repository
public class RefundRepository {

    private static final String COLUMNS =
            "id, refund_no, trade_no, app_id, out_refund_no, amount_fen, reason, status, created_at, finished_at";

    private final JdbcTemplate jdbc;

    public RefundRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(VpRefund refund) {
        jdbc.update(
                "INSERT INTO vp_refund_trades (refund_no, trade_no, app_id, out_refund_no, amount_fen, reason, "
                        + "status, created_at, finished_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                refund.refundNo(),
                refund.tradeNo(),
                refund.appId(),
                refund.outRefundNo(),
                refund.amountFen(),
                refund.reason(),
                refund.status(),
                Timestamp.from(refund.createdAt()),
                refund.finishedAt() == null ? null : Timestamp.from(refund.finishedAt()));
    }

    public Optional<VpRefund> findByOutRefundNo(String appId, String outRefundNo) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM vp_refund_trades WHERE app_id = ? AND out_refund_no = ?",
                        this::map,
                        appId,
                        outRefundNo)
                .stream()
                .findFirst();
    }

    public Optional<VpRefund> findByRefundNo(String refundNo) {
        return jdbc
                .query("SELECT " + COLUMNS + " FROM vp_refund_trades WHERE refund_no = ?", this::map, refundNo)
                .stream()
                .findFirst();
    }

    /** Sum of refunds already succeeded or still in flight for one trade. */
    public long sumActiveByTrade(String tradeNo) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount_fen), 0) FROM vp_refund_trades WHERE trade_no = ? "
                        + "AND status IN ('PROCESSING', 'SUCCESS')",
                Long.class,
                tradeNo);
        return sum == null ? 0L : sum;
    }

    /** PROCESSING -> SUCCESS; returns affected rows (idempotency anchor). */
    public int markSuccess(String refundNo, Instant now) {
        return jdbc.update(
                "UPDATE vp_refund_trades SET status = 'SUCCESS', finished_at = ? "
                        + "WHERE refund_no = ? AND status = 'PROCESSING'",
                Timestamp.from(now),
                refundNo);
    }

    /** PROCESSING -> FAILED; returns affected rows. */
    public int markFailed(String refundNo, Instant now) {
        return jdbc.update(
                "UPDATE vp_refund_trades SET status = 'FAILED', finished_at = ? "
                        + "WHERE refund_no = ? AND status = 'PROCESSING'",
                Timestamp.from(now),
                refundNo);
    }

    public List<VpRefund> listProcessingDue(Instant cutoff, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM vp_refund_trades WHERE status = 'PROCESSING' AND created_at <= ? "
                        + "ORDER BY id LIMIT ?",
                this::map,
                Timestamp.from(cutoff),
                limit);
    }

    public List<VpRefund> listForBill(Instant from, Instant to) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM vp_refund_trades WHERE (created_at >= ? AND created_at < ?) "
                        + "OR (finished_at >= ? AND finished_at < ?) ORDER BY id",
                this::map,
                Timestamp.from(from),
                Timestamp.from(to),
                Timestamp.from(from),
                Timestamp.from(to));
    }

    private VpRefund map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp finishedAt = rs.getTimestamp("finished_at");
        return new VpRefund(
                rs.getLong("id"),
                rs.getString("refund_no"),
                rs.getString("trade_no"),
                rs.getString("app_id"),
                rs.getString("out_refund_no"),
                rs.getLong("amount_fen"),
                rs.getString("reason"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                finishedAt == null ? null : finishedAt.toInstant());
    }
}
