package com.bookfriend.virtualpay.repo;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Merchant applications ({@code vp_apps}) and their versioned verification keys ({@code vp_merchant_keys}). */
@Repository
public class AppRepository {

    private final JdbcTemplate jdbc;

    public AppRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureApp(String appId, String merchantName, String merchantKeyPem, String notifyHost, Instant now) {
        jdbc.update(
                "INSERT IGNORE INTO vp_apps (app_id, merchant_name, merchant_public_key_pem, notify_allowed_host, "
                        + "status, created_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                appId,
                merchantName,
                merchantKeyPem,
                notifyHost,
                java.sql.Timestamp.from(now));
    }

    public void ensureMerchantKey(String appId, String kid, String publicKeyPem, Instant now) {
        jdbc.update(
                "INSERT IGNORE INTO vp_merchant_keys (app_id, kid, public_key_pem, status, activated_at) "
                        + "VALUES (?, ?, ?, 'ACTIVE', ?)",
                appId,
                kid,
                publicKeyPem,
                java.sql.Timestamp.from(now));
    }

    public Optional<AppRecord> findApp(String appId) {
        List<AppRecord> rows = jdbc.query(
                "SELECT app_id, merchant_name, notify_allowed_host, status FROM vp_apps WHERE app_id = ?",
                (rs, rowNum) -> new AppRecord(
                        rs.getString("app_id"),
                        rs.getString("merchant_name"),
                        rs.getString("notify_allowed_host"),
                        rs.getString("status")),
                appId);
        return rows.stream().findFirst();
    }

    /** Returns the active verification key PEM for {@code (appId, kid)}, if any. */
    public Optional<String> findActiveMerchantKey(String appId, String kid) {
        List<String> rows = jdbc.query(
                "SELECT public_key_pem FROM vp_merchant_keys WHERE app_id = ? AND kid = ? AND status = 'ACTIVE'",
                (rs, rowNum) -> rs.getString("public_key_pem"),
                appId,
                kid);
        return rows.stream().findFirst();
    }

    public record AppRecord(String appId, String merchantName, String notifyAllowedHost, String status) {}
}
