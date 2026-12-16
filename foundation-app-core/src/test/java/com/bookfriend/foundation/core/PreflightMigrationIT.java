package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = {
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=1",
        "spring.data.redis.timeout=300ms",
        "spring.data.redis.connect-timeout=300ms",
        "bookfriend.mq.enabled=false"
})
@Testcontainers
class PreflightMigrationIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-preflight-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Test
    void cleanMigratedSchemaPassesPreflight() throws Exception {
        Run run = runPreflight();
        assertEquals(0, run.exitCode(), run.output());
        assertTrue(run.output().contains("preflight ok"), run.output());
    }

    @Test
    void verifiedDeadCallbackBlocksDeployment() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, raw_payload, verified, status,
                     applied, received_at, updated_at, attempt_count)
                VALUES ('PAY-IT-DEAD', 'EXT-IT-DEAD', ?, ?, TRUE, 'DEAD', FALSE, ?, ?, 1)
                """, "a".repeat(64), new byte[]{1, 2, 3}, now, now);
        try {
            Run run = runPreflight();
            assertNotEquals(0, run.exitCode(), run.output());
            assertTrue(run.output().contains("verified DEAD callbacks exist"), run.output());
            assertTrue(run.output().contains("dead_verified_callbacks=1"), run.output());
        } finally {
            jdbc.update("DELETE FROM pay_callbacks WHERE payment_no = 'PAY-IT-DEAD'");
        }
    }

    @Test
    void duplicateActivePaymentsBlockDeployment() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("ALTER TABLE pay_payments DROP INDEX uk_pay_payments_active_order");
        try {
            jdbc.update("""
                    INSERT INTO pay_payments
                        (payment_no, order_id, user_id, amount_cents, channel, status,
                         idempotency_key, version, created_at, updated_at)
                    VALUES
                        ('PAY-IT-DUP-1', 990001, 99001, 100, 'MOCK', 'PAYING', 'it-dup-1', 0, ?, ?),
                        ('PAY-IT-DUP-2', 990001, 99001, 100, 'MOCK', 'INITIATED', 'it-dup-2', 0, ?, ?)
                    """, now, now, now, now);
            Run run = runPreflight();
            assertNotEquals(0, run.exitCode(), run.output());
            assertTrue(run.output().contains("duplicate active payments exist"), run.output());
            assertTrue(run.output().contains("duplicate_active_payments=1"), run.output());
        } finally {
            jdbc.update("DELETE FROM pay_payments WHERE payment_no LIKE 'PAY-IT-DUP-%'");
            jdbc.update("""
                    ALTER TABLE pay_payments
                        ADD UNIQUE KEY uk_pay_payments_active_order (active_order_id)
                    """);
        }
    }

    private Run runPreflight() throws Exception {
        Path script = Path.of("scripts", "preflight-migration.sh").toAbsolutePath();
        if (!Files.exists(script)) {
            script = Path.of("..", "scripts", "preflight-migration.sh").toAbsolutePath().normalize();
        }
        assertTrue(Files.exists(script), "preflight script not found: " + script);
        ProcessBuilder builder = new ProcessBuilder("bash", script.toString());
        builder.directory(script.getParent().getParent().toFile());
        builder.environment().put("BOOKFRIEND_PREFLIGHT_MYSQL_CONTAINER", MYSQL.getContainerId());
        builder.environment().put("BOOKFRIEND_PREFLIGHT_MYSQL_ROOT_PASSWORD", MYSQL.getPassword());
        builder.environment().put("BOOKFRIEND_PREFLIGHT_MYSQL_DATABASE", MYSQL.getDatabaseName());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return new Run(-1, output);
        }
        return new Run(process.exitValue(), output);
    }

    private record Run(int exitCode, String output) {
    }
}
