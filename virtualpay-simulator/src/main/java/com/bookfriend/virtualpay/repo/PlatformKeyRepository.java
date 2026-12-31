package com.bookfriend.virtualpay.repo;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Platform signing keys ({@code vp_platform_keys}); private keys are stored AES-GCM sealed. */
@Repository
public class PlatformKeyRepository {

    private final JdbcTemplate jdbc;

    public PlatformKeyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureKey(String kid, String publicKeyPem, String cipherKid, byte[] privateKeyCiphertext, Instant now) {
        jdbc.update(
                "INSERT IGNORE INTO vp_platform_keys (kid, public_key_pem, private_key_ciphertext, master_kid, "
                        + "status, activated_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                kid,
                publicKeyPem,
                privateKeyCiphertext,
                cipherKid,
                java.sql.Timestamp.from(now));
    }

    public Optional<PlatformKey> findActive(String kid) {
        List<PlatformKey> rows = jdbc.query(
                "SELECT kid, public_key_pem, private_key_ciphertext, master_kid, status FROM vp_platform_keys "
                        + "WHERE kid = ? AND status = 'ACTIVE'",
                (rs, rowNum) -> new PlatformKey(
                        rs.getString("kid"),
                        rs.getString("public_key_pem"),
                        rs.getBytes("private_key_ciphertext"),
                        rs.getString("master_kid")),
                kid);
        return rows.stream().findFirst();
    }

    public record PlatformKey(String kid, String publicKeyPem, byte[] privateKeyCiphertext, String masterKid) {}
}
