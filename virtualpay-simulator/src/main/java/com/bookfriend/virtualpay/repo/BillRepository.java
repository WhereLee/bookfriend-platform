package com.bookfriend.virtualpay.repo;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Persisted daily channel bills ({@code vp_bills}). */
@Repository
public class BillRepository {

    private final JdbcTemplate jdbc;

    public BillRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<StoredBill> find(LocalDate billDate) {
        List<StoredBill> rows = jdbc.query(
                "SELECT bill_date, content_json, checksum, generated_at FROM vp_bills WHERE bill_date = ?",
                (rs, rowNum) -> new StoredBill(
                        rs.getDate("bill_date").toLocalDate(),
                        rs.getString("content_json"),
                        rs.getString("checksum"),
                        rs.getTimestamp("generated_at").toInstant()),
                java.sql.Date.valueOf(billDate));
        return rows.stream().findFirst();
    }

    public void upsert(LocalDate billDate, String contentJson, String checksum, Instant now) {
        jdbc.update(
                "INSERT INTO vp_bills (bill_date, content_json, checksum, generated_at) VALUES (?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE content_json = VALUES(content_json), checksum = VALUES(checksum), "
                        + "generated_at = VALUES(generated_at)",
                java.sql.Date.valueOf(billDate),
                contentJson,
                checksum,
                java.sql.Timestamp.from(now));
    }

    public record StoredBill(LocalDate billDate, String contentJson, String checksum, Instant generatedAt) {}
}
