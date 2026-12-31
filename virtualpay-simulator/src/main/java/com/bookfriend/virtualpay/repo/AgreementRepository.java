package com.bookfriend.virtualpay.repo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Data access for channel auto-renew agreements ({@code vp_agreements}). */
@Repository
public class AgreementRepository {

    private static final String COLUMNS = "id, agreement_no, app_id, out_user_id, status, created_at, cancelled_at";

    private final JdbcTemplate jdbc;

    public AgreementRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(VpAgreement agreement) {
        jdbc.update(
                "INSERT INTO vp_agreements (agreement_no, app_id, out_user_id, status, created_at, cancelled_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                agreement.agreementNo(),
                agreement.appId(),
                agreement.outUserId(),
                agreement.status(),
                Timestamp.from(agreement.createdAt()),
                agreement.cancelledAt() == null ? null : Timestamp.from(agreement.cancelledAt()));
    }

    public Optional<VpAgreement> findByAgreementNo(String agreementNo) {
        return jdbc
                .query("SELECT " + COLUMNS + " FROM vp_agreements WHERE agreement_no = ?", this::map, agreementNo)
                .stream()
                .findFirst();
    }

    /** Row-locks the agreement so debits serialize against concurrent cancellation. */
    public Optional<VpAgreement> findByAgreementNoForUpdate(String agreementNo) {
        return jdbc
                .query(
                        "SELECT " + COLUMNS + " FROM vp_agreements WHERE agreement_no = ? FOR UPDATE",
                        this::map,
                        agreementNo)
                .stream()
                .findFirst();
    }

    /** SIGNED -> CANCELLED; returns affected rows (0 means it was not SIGNED). */
    public int cancel(String agreementNo, Instant now) {
        return jdbc.update(
                "UPDATE vp_agreements SET status = 'CANCELLED', cancelled_at = ? "
                        + "WHERE agreement_no = ? AND status = 'SIGNED'",
                Timestamp.from(now),
                agreementNo);
    }

    private VpAgreement map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp cancelledAt = rs.getTimestamp("cancelled_at");
        return new VpAgreement(
                rs.getLong("id"),
                rs.getString("agreement_no"),
                rs.getString("app_id"),
                rs.getString("out_user_id"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                cancelledAt == null ? null : cancelledAt.toInstant());
    }
}
