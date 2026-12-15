package com.bookfriend.foundation.core.recon;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class MockPayReconReportStore {

    private static final String COLUMNS = "id, run_at, scope, diff_json, status";

    private static final RowMapper<MockPayReconReportRow> ROW_MAPPER = (result, rowNum) ->
            new MockPayReconReportRow(
                    result.getLong("id"),
                    result.getObject("run_at", LocalDateTime.class),
                    result.getString("scope"),
                    result.getString("diff_json"),
                    result.getString("status"));

    private final JdbcTemplate jdbc;

    public MockPayReconReportStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public MockPayReconReportRow insert(LocalDateTime runAt, String scope, String diffJson,
                                        String status) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO mockpay_recon_reports
                        (run_at, scope, diff_json, status, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setObject(1, runAt);
            statement.setString(2, scope);
            statement.setString(3, diffJson);
            statement.setString(4, status);
            statement.setObject(5, runAt);
            return statement;
        }, keys);
        Number key = keys.getKey();
        return new MockPayReconReportRow(key == null ? 0L : key.longValue(), runAt, scope,
                diffJson, status);
    }

    public MockPayReconReportRow latest() {
        List<MockPayReconReportRow> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1",
                ROW_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public MockPayReconReportRow find(long id) {
        List<MockPayReconReportRow> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM mockpay_recon_reports WHERE id = ?",
                ROW_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<MockPayReconReportRow> list(int limit) {
        return jdbc.query(
                "SELECT " + COLUMNS + " FROM mockpay_recon_reports ORDER BY id DESC LIMIT ?",
                ROW_MAPPER, limit);
    }
}
