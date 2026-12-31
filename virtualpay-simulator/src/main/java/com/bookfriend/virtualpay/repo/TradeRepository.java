package com.bookfriend.virtualpay.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Data access for channel trades ({@code vp_trades}). */
@Repository
public class TradeRepository {

    private static final String COLUMNS =
            "id, trade_no, app_id, out_trade_no, amount_fen, subject, notify_url, agreement_out_user_id, "
                    + "agreement_no, status, expire_at, paid_at, created_at";

    private final JdbcTemplate jdbc;

    public TradeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(VpTrade trade) {
        jdbc.update(
                "INSERT INTO vp_trades (trade_no, app_id, out_trade_no, amount_fen, subject, notify_url, "
                        + "agreement_out_user_id, agreement_no, status, expire_at, paid_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                trade.tradeNo(),
                trade.appId(),
                trade.outTradeNo(),
                trade.amountFen(),
                trade.subject(),
                trade.notifyUrl(),
                trade.agreementOutUserId(),
                trade.agreementNo(),
                trade.status(),
                Timestamp.from(trade.expireAt()),
                trade.paidAt() == null ? null : Timestamp.from(trade.paidAt()),
                Timestamp.from(trade.createdAt()));
    }

    public Optional<VpTrade> findByOutTradeNo(String appId, String outTradeNo) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM vp_trades WHERE app_id = ? AND out_trade_no = ?",
                        this::map,
                        appId,
                        outTradeNo)
                .stream()
                .findFirst();
    }

    /** Row-locks the trade (used to serialize cumulative refund validation). */
    public Optional<VpTrade> findByOutTradeNoForUpdate(String appId, String outTradeNo) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM vp_trades WHERE app_id = ? AND out_trade_no = ? FOR UPDATE",
                        this::map,
                        appId,
                        outTradeNo)
                .stream()
                .findFirst();
    }

    public Optional<VpTrade> findByTradeNo(String tradeNo) {
        return jdbc.query("SELECT " + COLUMNS + " FROM vp_trades WHERE trade_no = ?", this::map, tradeNo).stream()
                .findFirst();
    }

    /** CREATED -> PAID; returns affected rows (0 means the trade was not in CREATED). */
    public int markPaid(String tradeNo, Instant now) {
        return jdbc.update(
                "UPDATE vp_trades SET status = 'PAID', paid_at = ? WHERE trade_no = ? AND status = 'CREATED'",
                Timestamp.from(now),
                tradeNo);
    }

    /** Binds the agreement signed on the cashier page to the trade; returns affected rows. */
    public int bindAgreement(String tradeNo, String agreementNo) {
        return jdbc.update(
                "UPDATE vp_trades SET agreement_no = ? WHERE trade_no = ? AND agreement_no IS NULL",
                agreementNo,
                tradeNo);
    }

    /** CREATED -> CLOSED; returns affected rows. */
    public int markClosed(String tradeNo) {
        return jdbc.update("UPDATE vp_trades SET status = 'CLOSED' WHERE trade_no = ? AND status = 'CREATED'", tradeNo);
    }

    public List<VpTrade> listForBill(Instant from, Instant to) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM vp_trades WHERE (created_at >= ? AND created_at < ?) "
                        + "OR (paid_at >= ? AND paid_at < ?) ORDER BY id",
                this::map,
                Timestamp.from(from),
                Timestamp.from(to),
                Timestamp.from(from),
                Timestamp.from(to));
    }

    private VpTrade map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp paidAt = rs.getTimestamp("paid_at");
        return new VpTrade(
                rs.getLong("id"),
                rs.getString("trade_no"),
                rs.getString("app_id"),
                rs.getString("out_trade_no"),
                rs.getLong("amount_fen"),
                rs.getString("subject"),
                rs.getString("notify_url"),
                rs.getString("agreement_out_user_id"),
                rs.getString("agreement_no"),
                rs.getString("status"),
                rs.getTimestamp("expire_at").toInstant(),
                paidAt == null ? null : paidAt.toInstant(),
                rs.getTimestamp("created_at").toInstant());
    }
}
