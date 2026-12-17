package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;

class PricingRuleMigrationIT {

    private static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 17, 0, 0);
    private static final String[][] EXPECTED = {
            {"mimo", "mimo-v2.6-flash", "1", "2"},
            {"mimo", "mimo-v2.6-pro", "4", "8"},
            {"deepseek", "deepseek-flash", "1", "2"},
            {"deepseek", "deepseek-v4-pro", "4", "8"},
            {"default", "default", "1", "2"}
    };

    private static JdbcTemplate jdbc;
    private static Flyway flyway;
    private static MigrateResult v32;

    @BeforeAll
    static void migrateToV31WithProductionLikeRules() {
        MYSQL.start();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("31"))
                .load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("""
                INSERT INTO qt_pricing_rules
                    (provider, model, input_credits_per_k, output_credits_per_k,
                     reasoning_credits_per_k, cached_credits_per_k, effective_from, active,
                     created_at)
                VALUES
                    ('p0', 'm1', 1, 2, 2, 0, '2026-01-01 00:00:00', FALSE,
                     '2026-12-16 00:00:00'),
                    ('mimo', 'mimo-v2.6-pro', 9, 18, 18, 0, '2030-01-01 00:00:00', TRUE,
                     '2026-12-01 00:00:00'),
                    ('deepseek', 'deepseek-flash', 7, 14, 14, 0, '2026-06-01 00:00:00', TRUE,
                     '2026-06-01 00:00:00'),
                    ('custom', 'legacy', 2, 4, 4, 0, '2026-01-01 00:00:00', TRUE,
                     '2026-01-01 00:00:00')
                """);
        flyway = Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration")
                .load();
        v32 = flyway.migrate();
    }

    @AfterAll
    static void stopDatabase() {
        MYSQL.stop();
    }

    @Test
    void migrationAddsReasoningZeroRulesRetiresOnlyLegacySeedsAndKeepsAdminRules() {
        assertEquals(1, v32.migrationsExecuted);
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM flyway_schema_history
                WHERE version = '32' AND success = TRUE
                """, Long.class));
        assertEquals(14L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM qt_pricing_rules", Long.class));

        for (String[] model : EXPECTED) {
            var legacy = rule(model[0], model[1], "2026-01-01 00:00:00");
            assertFalse((Boolean) legacy.get("active"));
            assertEquals(Long.parseLong(model[2]),
                    ((Number) legacy.get("input_credits_per_k")).longValue());
            assertEquals(Long.parseLong(model[3]),
                    ((Number) legacy.get("output_credits_per_k")).longValue());
            assertEquals(Long.parseLong(model[3]),
                    ((Number) legacy.get("reasoning_credits_per_k")).longValue());

            var current = rule(model[0], model[1], "2026-01-02 00:00:00");
            assertTrue((Boolean) current.get("active"));
            assertEquals(Long.parseLong(model[2]),
                    ((Number) current.get("input_credits_per_k")).longValue());
            assertEquals(Long.parseLong(model[3]),
                    ((Number) current.get("output_credits_per_k")).longValue());
            assertEquals(0L, ((Number) current.get("reasoning_credits_per_k")).longValue());
            assertEquals(0L, ((Number) current.get("cached_credits_per_k")).longValue());
        }

        var inactive = rule("p0", "m1", "2026-01-01 00:00:00");
        assertFalse((Boolean) inactive.get("active"));
        assertEquals(2L, ((Number) inactive.get("reasoning_credits_per_k")).longValue());

        var futureAdmin = rule("mimo", "mimo-v2.6-pro", "2030-01-01 00:00:00");
        assertTrue((Boolean) futureAdmin.get("active"));
        assertEquals(18L, ((Number) futureAdmin.get("reasoning_credits_per_k")).longValue());

        var pastAdmin = rule("deepseek", "deepseek-flash", "2026-06-01 00:00:00");
        assertTrue((Boolean) pastAdmin.get("active"));
        assertEquals(14L, ((Number) pastAdmin.get("reasoning_credits_per_k")).longValue());

        var unrelated = rule("custom", "legacy", "2026-01-01 00:00:00");
        assertTrue((Boolean) unrelated.get("active"));
        assertEquals(4L, ((Number) unrelated.get("reasoning_credits_per_k")).longValue());
    }

    @Test
    void selectionUsesCurrentRulesAtLiveClockAndPreservesAdminOverridesAndFutureRules() {
        for (String[] model : new String[][]{
                {"mimo", "mimo-v2.6-flash"},
                {"mimo", "mimo-v2.6-pro"},
                {"deepseek", "deepseek-v4-pro"},
                {"default", "default"}}) {
            var selected = selected(model[0], model[1], NOW);
            assertNotNull(selected);
            assertEquals("2026-01-02 00:00:00", selected.get("effective_from"));
            assertEquals(0L, ((Number) selected.get("reasoning_credits_per_k")).longValue());
        }

        var adminOverride = selected("deepseek", "deepseek-flash", NOW);
        assertNotNull(adminOverride);
        assertEquals("2026-06-01 00:00:00", adminOverride.get("effective_from"));
        assertEquals(14L, ((Number) adminOverride.get("reasoning_credits_per_k")).longValue());

        var beforeCutover = selected("mimo", "mimo-v2.6-flash",
                LocalDateTime.of(2026, 1, 1, 23, 59, 59));
        assertNull(beforeCutover);
        var atCutover = selected("mimo", "mimo-v2.6-flash",
                LocalDateTime.of(2026, 1, 2, 0, 0));
        assertNotNull(atCutover);
        assertEquals("2026-01-02 00:00:00", atCutover.get("effective_from"));

        var futureBefore = selected("mimo", "mimo-v2.6-pro", NOW);
        assertNotNull(futureBefore);
        assertEquals("2026-01-02 00:00:00", futureBefore.get("effective_from"));
        var futureAfter = selected("mimo", "mimo-v2.6-pro",
                LocalDateTime.of(2030, 6, 1, 0, 0));
        assertNotNull(futureAfter);
        assertEquals("2030-01-01 00:00:00", futureAfter.get("effective_from"));
        assertEquals(18L, ((Number) futureAfter.get("reasoning_credits_per_k")).longValue());

        var unknownModel = selected("nope", "unknown", NOW);
        assertNull(unknownModel);
        var fallback = selected("default", "default", NOW);
        assertNotNull(fallback);
        assertEquals(0L, ((Number) fallback.get("reasoning_credits_per_k")).longValue());
        assertEquals(1L, ((Number) fallback.get("input_credits_per_k")).longValue());
        assertEquals(2L, ((Number) fallback.get("output_credits_per_k")).longValue());
    }

    @Test
    void migrationRerunIsNoopAndSqlInsertsBeforeRetiringLegacySeeds() {
        MigrateResult rerun = flyway.migrate();
        assertEquals(0, rerun.migrationsExecuted);
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '32'", Long.class));
        assertEquals(14L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM qt_pricing_rules", Long.class));

        String sql = migrationSql();
        int insertAt = sql.indexOf("INSERT INTO qt_pricing_rules");
        int updateAt = sql.indexOf("UPDATE qt_pricing_rules");
        assertTrue(insertAt >= 0, "missing pricing rule insert");
        assertTrue(updateAt > insertAt, "legacy rules must be retired after inserting new rules");
    }

    private static Map<String, Object> rule(String provider, String model, String effectiveFrom) {
        return jdbc.queryForMap("""
                SELECT input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
                       cached_credits_per_k, active
                FROM qt_pricing_rules
                WHERE provider = ? AND model = ? AND effective_from = ?
                """, provider, model, effectiveFrom);
    }

    private static Map<String, Object> selected(String provider, String model, LocalDateTime at) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
                       cached_credits_per_k,
                       DATE_FORMAT(effective_from, '%Y-%m-%d %H:%i:%s') AS effective_from
                FROM qt_pricing_rules
                WHERE active = TRUE AND effective_from <= ? AND provider = ? AND model = ?
                ORDER BY effective_from DESC, id DESC
                LIMIT 1
                """, at, provider, model);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String migrationSql() {
        try (InputStream input = PricingRuleMigrationIT.class.getClassLoader()
                .getResourceAsStream("db/migration/V32__pricing_reasoning_zero.sql")) {
            assertNotNull(input, "V32 migration resource missing");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
    }
}
