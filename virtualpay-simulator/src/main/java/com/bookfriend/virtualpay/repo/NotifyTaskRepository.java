package com.bookfriend.virtualpay.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Outbound callback queue ({@code vp_notify_tasks}) with retry schedule and DEAD state. */
@Repository
public class NotifyTaskRepository {

    private static final String COLUMNS =
            "t.id, t.notify_id, t.event_type, t.trade_no, t.refund_no, t.payload_json, tr.notify_url, "
                    + "t.attempts, t.max_attempts, t.next_retry_at, t.status";

    private final JdbcTemplate jdbc;

    public NotifyTaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(
            String notifyId,
            String eventType,
            String tradeNo,
            String refundNo,
            String payloadJson,
            int maxAttempts,
            Instant now) {
        jdbc.update(
                "INSERT INTO vp_notify_tasks (notify_id, event_type, trade_no, refund_no, payload_json, attempts, "
                        + "max_attempts, next_retry_at, status, created_at, updated_at) "
                        + "SELECT ?, ?, ?, ?, ?, 0, ?, ?, 'PENDING', ?, ? FROM vp_trades WHERE trade_no = ?",
                notifyId,
                eventType,
                tradeNo,
                refundNo,
                payloadJson,
                maxAttempts,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now),
                tradeNo);
    }

    public List<VpNotifyTask> listDue(Instant now, int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM vp_notify_tasks t JOIN vp_trades tr ON tr.trade_no = t.trade_no "
                        + "WHERE t.status = 'PENDING' AND t.next_retry_at <= ? "
                        + "ORDER BY t.next_retry_at, t.id LIMIT ?",
                this::map,
                Timestamp.from(now),
                limit);
    }

    public void markSuccess(long id, int httpStatus, String response, Instant now) {
        jdbc.update(
                "UPDATE vp_notify_tasks SET status = 'SUCCESS', attempts = attempts + 1, last_http_status = ?, "
                        + "last_response = ?, updated_at = ? WHERE id = ?",
                httpStatus,
                truncate(response),
                Timestamp.from(now),
                id);
    }

    public void markRetry(
            long id,
            int attempts,
            String status,
            Instant nextRetryAt,
            Integer httpStatus,
            String response,
            Instant now) {
        jdbc.update(
                "UPDATE vp_notify_tasks SET status = ?, attempts = ?, next_retry_at = ?, last_http_status = ?, "
                        + "last_response = ?, updated_at = ? WHERE id = ?",
                status,
                attempts,
                Timestamp.from(nextRetryAt),
                httpStatus,
                truncate(response),
                Timestamp.from(now),
                id);
    }

    /** Re-queues a DEAD notification (operator resend); returns affected rows. */
    public int resetForResend(String notifyId, Instant now) {
        return jdbc.update(
                "UPDATE vp_notify_tasks SET status = 'PENDING', attempts = 0, next_retry_at = ?, updated_at = ? "
                        + "WHERE notify_id = ? AND status = 'DEAD'",
                Timestamp.from(now),
                Timestamp.from(now),
                notifyId);
    }

    public int countPending() {
        Integer count =
                jdbc.queryForObject("SELECT COUNT(*) FROM vp_notify_tasks WHERE status = 'PENDING'", Integer.class);
        return count == null ? 0 : count;
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }

    private VpNotifyTask map(ResultSet rs, int rowNum) throws SQLException {
        return new VpNotifyTask(
                rs.getLong("id"),
                rs.getString("notify_id"),
                rs.getString("event_type"),
                rs.getString("trade_no"),
                rs.getString("refund_no"),
                rs.getString("payload_json"),
                rs.getString("notify_url"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getTimestamp("next_retry_at").toInstant(),
                rs.getString("status"));
    }
}
