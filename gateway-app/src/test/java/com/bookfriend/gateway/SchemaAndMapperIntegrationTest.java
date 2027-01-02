package com.bookfriend.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Real MySQL integration test: Flyway schema, constraints, seeded accounts and MyBatis type handlers. */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class SchemaAndMapperIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    UserMapper userMapper;

    @Autowired
    WalletMapper walletMapper;

    @Test
    void flywayCreatesAllDocumentedTables() {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()", String.class);
        assertThat(tables)
                .contains(
                        "users",
                        "refresh_tokens",
                        "device_codes",
                        "service_tokens",
                        "plans",
                        "credit_packs",
                        "subscriptions",
                        "credit_grants",
                        "pricing_rules",
                        "upstream_channels",
                        "chat_requests",
                        "holds",
                        "wallets",
                        "ledger_accounts",
                        "ledger_entries",
                        "payment_orders",
                        "refund_orders",
                        "payment_callbacks",
                        "reconciliation_runs",
                        "reconciliation_items",
                        "outbox_events",
                        "notifications",
                        "audit_logs",
                        "idempotency_keys",
                        "support_tickets",
                        "support_ticket_messages",
                        "support_ticket_attachments",
                        "outbound_messages",
                        "password_reset_codes",
                        "support_staff",
                        "kb_articles",
                        "assistant_runs",
                        "kb_interactions");
        String version = jdbc.queryForObject(
                "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank DESC LIMIT 1",
                String.class);
        // OPS-27: assert against the newest migration file instead of a hard-coded number.
        assertThat(version).isEqualTo(latestMigrationVersion());
        List<String> indexNames = jdbc.queryForList(
                "SELECT DISTINCT index_name FROM information_schema.statistics "
                        + "WHERE table_schema = DATABASE() AND table_name IN ('refund_orders', 'chat_requests', 'kb_articles', 'users')",
                String.class);
        assertThat(indexNames)
                .contains(
                        "idx_refund_orders_status_created",
                        "idx_chat_requests_created",
                        "uk_kb_articles_slug",
                        "uk_users_email");
        List<String> kbVersionColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'kb_articles'",
                String.class);
        assertThat(kbVersionColumns).contains("version", "helpful_count", "unhelpful_count");
        List<String> userSecurityColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'users'",
                String.class);
        assertThat(userSecurityColumns)
                .contains("token_version", "must_change_password", "pwd_expires_at", "ops_scope");
        List<String> channelColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'upstream_channels'",
                String.class);
        assertThat(channelColumns).contains("api_key_last4");
        List<String> refreshTokenColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'refresh_tokens'",
                String.class);
        assertThat(refreshTokenColumns).contains("client_name", "user_agent", "last_seen_at");
        List<String> subscriptionLifecycleColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'subscriptions'",
                String.class);
        assertThat(subscriptionLifecycleColumns)
                .contains(
                        "cancel_requested_at",
                        "agreement_cancelled_at",
                        "agreement_cancel_attempts",
                        "agreement_cancel_last_attempt_at",
                        "pending_plan_id",
                        "pending_plan_requested_at");
        List<String> ticketColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'support_tickets'",
                String.class);
        assertThat(ticketColumns)
                .contains(
                        "ticket_no",
                        "user_id",
                        "category",
                        "subject",
                        "status",
                        "resolution",
                        "resolution_note",
                        "assigned_ops_id",
                        "first_response_due_at",
                        "resolve_due_at",
                        "first_responded_at",
                        "first_response_breached_at",
                        "resolve_breached_at",
                        "refund_no",
                        "priority",
                        "priority_source",
                        "tags",
                        "triage_rule",
                        "possible_duplicate_of",
                        "escalated_at",
                        "assigned_at",
                        "reopen_count",
                        "satisfaction",
                        "satisfaction_note",
                        "rated_at");
        List<String> ticketMessageColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'support_ticket_messages'",
                String.class);
        assertThat(ticketMessageColumns).contains("ticket_id", "author_role", "author_id", "body");
        List<String> attachmentColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'support_ticket_attachments'",
                String.class);
        assertThat(attachmentColumns)
                .contains(
                        "ticket_id",
                        "uploader_role",
                        "file_name",
                        "content_type",
                        "size_bytes",
                        "sha256",
                        "content",
                        "storage",
                        "storage_key",
                        "created_at");
        List<String> staffColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'support_staff'",
                String.class);
        assertThat(staffColumns).contains("user_id", "display_name", "categories", "max_open", "on_duty");
        List<String> kbColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'kb_articles'",
                String.class);
        assertThat(kbColumns)
                .contains("slug", "title", "body_md", "tags", "status", "helpful_count", "unhelpful_count");
        List<String> kbInteractionColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'kb_interactions'",
                String.class);
        assertThat(kbInteractionColumns).contains("user_id", "article_id", "kind", "query_text", "created_at");
        List<String> runColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'assistant_runs'",
                String.class);
        assertThat(runColumns)
                .contains("ticket_id", "kind", "provider", "degraded", "evidence_refs", "output_json", "status");
        List<String> messageColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'support_ticket_messages'",
                String.class);
        assertThat(messageColumns).contains("assistant_run_id");
        List<String> outboundColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'outbound_messages'",
                String.class);
        assertThat(outboundColumns).contains("channel", "recipient", "template", "body", "code");
        List<String> resetCodeColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'password_reset_codes'",
                String.class);
        assertThat(resetCodeColumns).contains("user_id", "code_hash", "attempts", "expires_at", "consumed_at");
        List<String> deviceCodeColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'device_codes'",
                String.class);
        assertThat(deviceCodeColumns).contains("last_polled_at");
        List<String> itemColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'reconciliation_items'",
                String.class);
        assertThat(itemColumns).contains("dedupe_key");
        List<String> orderColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'payment_orders'",
                String.class);
        assertThat(orderColumns).contains("purpose");
        List<String> subscriptionColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'subscriptions'",
                String.class);
        assertThat(subscriptionColumns).contains("auto_debit_agreement_no", "grace_until", "renewal_failures");
        assertThat(subscriptionColumns).contains("renewal_last_attempt_at");
    }

    @Test
    void systemLedgerAccountsAreSeededExactlyOnce() {
        List<String> types = jdbc.queryForList(
                "SELECT account_type FROM ledger_accounts WHERE user_id IS NULL ORDER BY id", String.class);
        assertThat(types).containsExactly("SYS_GRANT", "SYS_CONSUMPTION", "SYS_EXPIRE", "SYS_ADJUSTMENT", "SYS_REFUND");
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_accounts WHERE account_type = 'SYS_GRANT' AND user_id IS NULL",
                Integer.class);
        assertThat(count).isEqualTo(1);
    }

    @Test
    void chatRequestsTableStoresNoConversationContent() {
        List<String> columns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'chat_requests'",
                String.class);
        assertThat(columns).doesNotContain("messages", "content", "prompt", "completion", "response_body", "body");
    }

    @Test
    void walletCheckConstraintRejectsHeldExceedingBalance() {
        long userId = 9_000_000_001L;
        assertThatThrownBy(() -> jdbc.update(
                        "INSERT INTO wallets (user_id, sub_balance_micros, sub_held_micros, "
                                + "pack_balance_micros, pack_held_micros, version, updated_at) "
                                + "VALUES (?, 100, 200, 0, 0, 0, NOW(3))",
                        userId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_wallets_sub_held");
    }

    @Test
    void userMapperRoundTripAndUniqueEmailEnforcement() {
        String email = UUID.randomUUID() + "@it.example.test";
        Instant now = Instant.parse("2026-12-30T05:00:00Z");
        UserRow user = new UserRow();
        user.setEmail(email);
        user.setPasswordHash("{bcrypt}$2a$12$abcdefghijklmnopqrstuv");
        user.setRole("READER");
        user.setStatus("ACTIVE");
        user.setCreatedAt(now);
        user.setUpdatedAt(now);

        long id = 0;
        try {
            assertThat(userMapper.insert(user)).isEqualTo(1);
            id = user.getId();
            assertThat(id).isPositive();
            UserRow byEmail = userMapper.selectByEmail(email);
            assertThat(byEmail).isNotNull();
            assertThat(byEmail.getId()).isEqualTo(id);
            assertThat(byEmail.getEmail()).isEqualTo(email);
            assertThat(byEmail.getRole()).isEqualTo("READER");
            assertThat(byEmail.getCreatedAt()).isEqualTo(now);
            assertThat(userMapper.selectById(id).getEmail()).isEqualTo(email);
            assertThat(userMapper.count()).isPositive();

            UserRow duplicate = new UserRow();
            duplicate.setEmail(email);
            duplicate.setPasswordHash("{bcrypt}duplicate");
            duplicate.setRole("READER");
            duplicate.setStatus("ACTIVE");
            duplicate.setCreatedAt(now);
            duplicate.setUpdatedAt(now);
            assertThatThrownBy(() -> userMapper.insert(duplicate)).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            if (id > 0) {
                jdbc.update("DELETE FROM users WHERE id = ?", id);
            } else {
                jdbc.update("DELETE FROM users WHERE email = ?", email);
            }
        }
    }

    @Test
    void walletMapperWritesAndReadsMicrosViaTypeHandler() {
        long userId = 9_000_000_002L;
        WalletRow wallet = new WalletRow();
        wallet.setUserId(userId);
        wallet.setSubBalanceMicros(Micros.of(1_250_000));
        wallet.setSubHeldMicros(Micros.of(250_000));
        wallet.setPackBalanceMicros(Micros.of(8_000_000));
        wallet.setPackHeldMicros(Micros.ZERO);
        wallet.setVersion(0);
        wallet.setUpdatedAt(Instant.parse("2026-12-30T05:30:00Z"));
        try {
            assertThat(walletMapper.insert(wallet)).isEqualTo(1);
            WalletRow loaded = walletMapper.selectByUserId(userId);
            assertThat(loaded).isNotNull();
            assertThat(loaded.getSubBalanceMicros()).isEqualTo(Micros.of(1_250_000));
            assertThat(loaded.getSubHeldMicros()).isEqualTo(Micros.of(250_000));
            assertThat(loaded.getPackBalanceMicros()).isEqualTo(Micros.of(8_000_000));
            assertThat(loaded.getPackHeldMicros()).isEqualTo(Micros.ZERO);
            assertThat(loaded.getUpdatedAt()).isEqualTo(Instant.parse("2026-12-30T05:30:00Z"));
        } finally {
            jdbc.update("DELETE FROM wallets WHERE user_id = ?", userId);
        }
    }

    /** Reads the highest {@code V<number>__*.sql} version under {@code db/migration}. */
    private static String latestMigrationVersion() {
        try {
            java.net.URL url =
                    SchemaAndMapperIntegrationTest.class.getClassLoader().getResource("db/migration");
            java.nio.file.Path dir = java.nio.file.Path.of(url.toURI());
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
                return files.map(path -> path.getFileName().toString())
                        .map(name -> java.util.regex.Pattern.compile("^V(\\d+)__.*\\.sql$")
                                .matcher(name))
                        .filter(java.util.regex.Matcher::matches)
                        .map(matcher -> Integer.parseInt(matcher.group(1)))
                        .max(Integer::compareTo)
                        .map(String::valueOf)
                        .orElseThrow(() -> new IllegalStateException("no migration files found"));
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot determine latest migration version", e);
        }
    }
}
