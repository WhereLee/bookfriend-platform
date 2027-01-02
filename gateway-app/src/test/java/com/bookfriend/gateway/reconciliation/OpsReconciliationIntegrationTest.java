package com.bookfriend.gateway.reconciliation;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** M4 reconciliation: USAGE/LEDGER checks, idempotent OPEN diffs, ops resolution + linked adjustment. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class OpsReconciliationIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    WalletService walletService;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    BusinessCalendar calendar;

    private final List<Long> userIds = new ArrayList<>();
    private final List<String> requestIds = new ArrayList<>();
    private long auditStartId;
    private long itemStartId;
    private long runStartId;

    @BeforeEach
    void captureBaselines() {
        auditStartId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_logs", Long.class);
        itemStartId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM reconciliation_items", Long.class);
        runStartId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM reconciliation_runs", Long.class);
    }

    @AfterEach
    void cleanUp() {
        for (String requestId : requestIds) {
            jdbc.update("DELETE FROM ledger_entries WHERE request_id = ?", requestId);
            jdbc.update("DELETE FROM holds WHERE request_id = ?", requestId);
            jdbc.update("DELETE FROM chat_requests WHERE request_id = ?", requestId);
        }
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
        jdbc.update("DELETE FROM reconciliation_items WHERE id > ?", itemStartId);
        jdbc.update("DELETE FROM reconciliation_runs WHERE id > ?", runStartId);
        jdbc.update("DELETE FROM audit_logs WHERE id > ?", auditStartId);
    }

    @Test
    void ledgerReconciliationDetectsWalletHoldAndGroupDiffsAndOpsCanResolveWithAdjustment() throws Exception {
        Session reader = register("recon-ledger");
        transactionTemplate.executeWithoutResult(status ->
                walletService.applyGrant(reader.userId(), Bucket.PACK, Micros.of(1_000_000L), "TEST_GRANT", "recon"));
        Session ops = registerOps("recon-ops");

        // Tamper: wallet cache +700, an extra unbalanced ledger entry +300 and an open hold without wallet hold.
        jdbc.update(
                "UPDATE wallets SET pack_balance_micros = pack_balance_micros + 700 WHERE user_id = ?",
                reader.userId());
        long packAccountId = jdbc.queryForObject(
                "SELECT id FROM ledger_accounts WHERE account_type = 'USER_PACK' AND user_id = ?",
                Long.class,
                reader.userId());
        String badGroup = UUID.randomUUID().toString().replace("-", "");
        jdbc.update(
                "INSERT INTO ledger_entries (entry_group, account_id, amount_micros, entry_type, note, created_at) "
                        + "VALUES (?, ?, 300, 'TEST', 'unbalanced recon fixture', UTC_TIMESTAMP(3))",
                badGroup,
                packAccountId);
        String heldRequest = insertHeldCase(reader.userId(), 500L, "HELD", "UTC_TIMESTAMP() + INTERVAL 1 HOUR");
        LocalDate today = calendar.bizDate(java.time.Instant.now());

        HttpResponse<String> runResponse = postJson(
                port,
                "/api/ops/reconciliation/runs",
                ops.token(),
                "{\"kind\":\"LEDGER\",\"bizDate\":\"" + today + "\"}");
        assertThat(runResponse.statusCode()).isEqualTo(200);
        JsonNode runBody = json(runResponse.body());
        assertThat(runBody.get("kind").asText()).isEqualTo("LEDGER");
        assertThat(runBody.get("bizDate").asText()).isEqualTo(today.toString());
        assertThat(runBody.get("created").asInt()).isGreaterThanOrEqualTo(3);

        HttpResponse<String> mismatchResponse = get(
                port,
                "/api/ops/reconciliation/items?kind=LEDGER&status=OPEN&type=WALLET_LEDGER_MISMATCH&limit=200",
                ops.token(),
                null);
        assertThat(mismatchResponse.statusCode()).isEqualTo(200);
        JsonNode ledgerMismatch = findItem(
                json(mismatchResponse.body()).get("items"),
                "WALLET_LEDGER_MISMATCH",
                "userId=" + reader.userId() + "; bucket=PACK");
        assertThat(ledgerMismatch).isNotNull();
        assertThat(ledgerMismatch.get("localMicros").asLong()).isEqualTo(1_000_700L);
        assertThat(ledgerMismatch.get("externalMicros").asLong()).isEqualTo(1_000_300L);
        assertThat(ledgerMismatch.get("diffMicros").asLong()).isEqualTo(400L);
        JsonNode holdMismatch = findItem(
                json(get(
                                        port,
                                        "/api/ops/reconciliation/items?kind=LEDGER&status=OPEN&type=WALLET_HOLD_MISMATCH&limit=200",
                                        ops.token(),
                                        null)
                                .body())
                        .get("items"),
                "WALLET_HOLD_MISMATCH",
                "userId=" + reader.userId() + "; bucket=PACK");
        assertThat(holdMismatch).isNotNull();
        assertThat(holdMismatch.get("externalMicros").asLong()).isEqualTo(500L);
        assertThat(holdMismatch.get("diffMicros").asLong()).isEqualTo(-500L);
        Long groupItemIdRaw = jdbc.queryForObject(
                "SELECT i.id FROM reconciliation_items i JOIN reconciliation_runs r ON r.id = i.run_id "
                        + "WHERE r.kind = 'LEDGER' AND r.biz_date = ? AND i.type = 'LEDGER_GROUP_IMBALANCED' AND i.note = ? "
                        + "ORDER BY i.id DESC LIMIT 1",
                Long.class,
                today,
                "entryGroup=" + badGroup);
        assertThat(groupItemIdRaw).isNotNull();
        JsonNode groupItem = json(get(port, "/api/ops/reconciliation/items/" + groupItemIdRaw, ops.token(), null)
                .body());
        assertThat(groupItem.get("diffMicros").asLong()).isEqualTo(300L);
        assertThat(groupItem.get("status").asText()).isEqualTo("OPEN");

        // Rerun is idempotent: no duplicate OPEN items, no mutation of wallet/ledger/holds.
        int ledgerRowsBefore = count("SELECT COUNT(*) FROM ledger_entries");
        long walletBefore = packBalance(reader.userId());
        JsonNode rerun = json(postJson(
                        port,
                        "/api/ops/reconciliation/runs",
                        ops.token(),
                        "{\"kind\":\"LEDGER\",\"bizDate\":\"" + today + "\"}")
                .body());
        assertThat(rerun.get("created").asInt()).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_entries")).isEqualTo(ledgerRowsBefore);
        assertThat(packBalance(reader.userId())).isEqualTo(walletBefore);

        // Reader cannot resolve; ops needs a note; CONFIRM marks RESOLVED with resolver + audit.
        long holdItemId = holdMismatch.get("id").asLong();
        HttpResponse<String> readerResolve = postJson(
                port,
                "/api/ops/reconciliation/items/" + holdItemId + "/resolve",
                reader.token(),
                "{\"action\":\"CONFIRM\",\"note\":\"nope\"}");
        assertThat(readerResolve.statusCode()).isEqualTo(403);
        HttpResponse<String> blankNote = postJson(
                port,
                "/api/ops/reconciliation/items/" + holdItemId + "/resolve",
                ops.token(),
                "{\"action\":\"CONFIRM\",\"note\":\"   \"}");
        assertThat(blankNote.statusCode()).isEqualTo(400);
        HttpResponse<String> confirmed = postJson(
                port,
                "/api/ops/reconciliation/items/" + holdItemId + "/resolve",
                ops.token(),
                "{\"action\":\"CONFIRM\",\"note\":\"确认是测试夹具\"}");
        assertThat(confirmed.statusCode()).isEqualTo(200);
        JsonNode resolvedItem = json(confirmed.body());
        assertThat(resolvedItem.get("status").asText()).isEqualTo("RESOLVED");
        assertThat(resolvedItem.get("resolvedBy").asLong()).isEqualTo(ops.userId());
        assertThat(resolvedItem.get("resolvedAt").isNull()).isFalse();
        assertThat(resolvedItem.get("note").asText()).endsWith("resolution=确认是测试夹具");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'RECON_ITEM_RESOLVE' AND target_id = ? "
                                + "AND actor_id = ? AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, Long.toString(holdItemId), Long.toString(ops.userId())))
                .isEqualTo(1);
        HttpResponse<String> again = postJson(
                port,
                "/api/ops/reconciliation/items/" + holdItemId + "/resolve",
                ops.token(),
                "{\"action\":\"IGNORE\",\"note\":\"重复处置\"}");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(json(again.body()).get("error").get("code").asText()).isEqualTo("CONFLICT");

        long groupItemId = groupItem.get("id").asLong();
        HttpResponse<String> ignored = postJson(
                port,
                "/api/ops/reconciliation/items/" + groupItemId + "/resolve",
                ops.token(),
                "{\"action\":\"IGNORE\",\"note\":\"测试夹具忽略\"}");
        assertThat(ignored.statusCode()).isEqualTo(200);
        assertThat(json(ignored.body()).get("status").asText()).isEqualTo("IGNORED");

        // Adjustment linked to the wallet/ledger diff item resolves it atomically and posts a balanced pair.
        long diffItemId = ledgerMismatch.get("id").asLong();
        HttpResponse<String> adjust = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + reader.userId()
                        + ",\"bucket\":\"PACK\",\"amountMicros\":-400,\"reason\":\"冲回测试差异\","
                        + "\"reconciliationItemId\":" + diffItemId + "}",
                java.util.Map.of("Idempotency-Key", "adj-" + UUID.randomUUID()));
        assertThat(adjust.statusCode()).isEqualTo(201);
        JsonNode adjustBody = json(adjust.body());
        assertThat(adjustBody.get("entryGroup").asText()).hasSize(32);
        assertThat(adjustBody.get("reconciliationItemId").asLong()).isEqualTo(diffItemId);
        assertThat(packBalance(reader.userId())).isEqualTo(1_000_300L);
        JsonNode linked = json(get(port, "/api/ops/reconciliation/items/" + diffItemId, ops.token(), null)
                .body());
        assertThat(linked.get("status").asText()).isEqualTo("RESOLVED");
        assertThat(linked.get("note").asText())
                .contains("adjustment " + adjustBody.get("entryGroup").asText());
        assertThat(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(amount_micros), 0) FROM ledger_entries WHERE entry_group = ?",
                        Long.class,
                        adjustBody.get("entryGroup").asText()))
                .isZero();
        // Same run already carries the resolved item, so rerunning does not recreate a duplicate diff.
        JsonNode afterRerun = json(postJson(
                        port,
                        "/api/ops/reconciliation/runs",
                        ops.token(),
                        "{\"kind\":\"LEDGER\",\"bizDate\":\"" + today + "\"}")
                .body());
        assertThat(afterRerun.get("created").asInt()).isZero();
    }

    @Test
    void usageReconciliationDetectsRequestLedgerHoldAndStuckHoldMismatchesWithoutMutatingMoney() throws Exception {
        Session reader = register("recon-usage");
        String reqLedger = newRequestId();
        insertChatRequest(reqLedger, reader.userId(), "SETTLED", "COMPLETED", 500L);
        insertHold(reqLedger, reader.userId(), 0L, 0L, "SETTLED", "UTC_TIMESTAMP() + INTERVAL 1 HOUR");

        String reqHold = newRequestId();
        insertChatRequest(reqHold, reader.userId(), "SETTLED", "COMPLETED", 300L);
        insertHold(reqHold, reader.userId(), 0L, 0L, "HELD", "UTC_TIMESTAMP() + INTERVAL 1 HOUR");
        // Balanced consumption ledger for reqHold so only the hold-status mismatch remains.
        jdbc.update(
                "INSERT IGNORE INTO ledger_accounts (account_type, user_id, created_at) VALUES ('USER_PACK', ?, UTC_TIMESTAMP(3))",
                reader.userId());
        long packAccount = jdbc.queryForObject(
                "SELECT id FROM ledger_accounts WHERE account_type = 'USER_PACK' AND user_id = ?",
                Long.class,
                reader.userId());
        long sysConsumption = jdbc.queryForObject(
                "SELECT id FROM ledger_accounts WHERE account_type = 'SYS_CONSUMPTION' AND user_id IS NULL",
                Long.class);
        String consumptionGroup = UUID.randomUUID().toString().replace("-", "");
        jdbc.update(
                "INSERT INTO ledger_entries (entry_group, account_id, amount_micros, entry_type, request_id, note, created_at) "
                        + "VALUES (?, ?, -300, 'CONSUMPTION', ?, 'usage recon fixture', UTC_TIMESTAMP(3)), "
                        + "(?, ?, 300, 'CONSUMPTION', ?, 'usage recon fixture', UTC_TIMESTAMP(3))",
                consumptionGroup,
                packAccount,
                reqHold,
                consumptionGroup,
                sysConsumption,
                reqHold);

        String stuckReq = newRequestId();
        insertChatRequest(stuckReq, reader.userId(), "HELD", "STREAMING", 700L);
        insertHold(stuckReq, reader.userId(), 0L, 700L, "HELD", "UTC_TIMESTAMP() - INTERVAL 1 HOUR");

        Session ops = registerOps("recon-usage-ops");
        LocalDate today = calendar.bizDate(java.time.Instant.now());
        int ledgerBefore = count("SELECT COUNT(*) FROM ledger_entries");
        int holdsBefore = count("SELECT COUNT(*) FROM holds");
        HttpResponse<String> run = postJson(
                port,
                "/api/ops/reconciliation/runs",
                ops.token(),
                "{\"kind\":\"USAGE\",\"bizDate\":\"" + today + "\"}");
        assertThat(run.statusCode()).isEqualTo(200);
        JsonNode runBody = json(run.body());
        assertThat(runBody.get("checked").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(runBody.get("created").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM ledger_entries")).isEqualTo(ledgerBefore);
        assertThat(count("SELECT COUNT(*) FROM holds")).isEqualTo(holdsBefore);

        JsonNode ledgerItems = json(get(
                                port,
                                "/api/ops/reconciliation/items?kind=USAGE&status=OPEN&requestId=" + reqLedger
                                        + "&type=REQUEST_LEDGER_MISMATCH&limit=50",
                                ops.token(),
                                null)
                        .body())
                .get("items");
        assertThat(ledgerItems.size()).isEqualTo(1);
        JsonNode ledgerMismatch = ledgerItems.get(0);
        assertThat(ledgerMismatch.get("localMicros").asLong()).isEqualTo(500L);
        assertThat(ledgerMismatch.get("externalMicros").asLong()).isZero();
        assertThat(ledgerMismatch.get("diffMicros").asLong()).isEqualTo(500L);
        // reqHold has a balanced consumption ledger entry, so it only shows the hold-status mismatch.
        assertThat(json(get(
                                        port,
                                        "/api/ops/reconciliation/items?kind=USAGE&status=OPEN&requestId=" + reqHold
                                                + "&type=REQUEST_LEDGER_MISMATCH&limit=50",
                                        ops.token(),
                                        null)
                                .body())
                        .get("items")
                        .size())
                .isZero();
        JsonNode holdItems = json(get(
                                port,
                                "/api/ops/reconciliation/items?kind=USAGE&status=OPEN&requestId=" + reqHold
                                        + "&type=HOLD_SETTLE_MISMATCH&limit=50",
                                ops.token(),
                                null)
                        .body())
                .get("items");
        assertThat(holdItems.size()).isEqualTo(1);
        assertThat(holdItems.get(0).get("note").asText()).contains("holdStatus=HELD");
        JsonNode stuckItems = json(get(
                                port,
                                "/api/ops/reconciliation/items?kind=USAGE&status=OPEN&requestId=" + stuckReq
                                        + "&type=STUCK_HELD&limit=50",
                                ops.token(),
                                null)
                        .body())
                .get("items");
        assertThat(stuckItems.size()).isEqualTo(1);
        JsonNode stuck = stuckItems.get(0);
        assertThat(stuck.get("localMicros").asLong()).isEqualTo(700L);
        assertThat(stuck.get("diffMicros").asLong()).isEqualTo(700L);

        // Rerun creates nothing new; original amount fields never change.
        JsonNode rerun = json(postJson(
                        port,
                        "/api/ops/reconciliation/runs",
                        ops.token(),
                        "{\"kind\":\"USAGE\",\"bizDate\":\"" + today + "\"}")
                .body());
        assertThat(rerun.get("created").asInt()).isZero();
    }

    @Test
    void reconciliationApisValidateRoleInputsAndAuditPaymentChannelFailure() throws Exception {
        Session reader = register("recon-roles");
        Session ops = registerOps("recon-roles-ops");
        assertThat(postJson(port, "/api/ops/reconciliation/runs", reader.token(), "{\"kind\":\"USAGE\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(get(port, "/api/ops/reconciliation/runs", null, null).statusCode())
                .isEqualTo(401);
        assertThat(postJson(port, "/api/ops/reconciliation/runs", ops.token(), "{\"kind\":\"BAD\"}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(get(port, "/api/ops/reconciliation/items?limit=0", ops.token(), null)
                        .statusCode())
                .isEqualTo(400);
        assertThat(get(port, "/api/ops/reconciliation/items?status=BAD", ops.token(), null)
                        .statusCode())
                .isEqualTo(400);

        // OPS-17: future business dates are rejected instead of producing bogus COMPLETED runs.
        LocalDate farDay = LocalDate.of(2030, 1, 1);
        HttpResponse<String> farRun = postJson(
                port,
                "/api/ops/reconciliation/runs",
                ops.token(),
                "{\"kind\":\"USAGE\",\"bizDate\":\"" + farDay + "\"}");
        assertThat(farRun.statusCode()).isEqualTo(400);
        assertThat(get(port, "/api/ops/reconciliation/runs?kind=USAGE&bizDate=" + farDay, ops.token(), null)
                        .statusCode())
                .isEqualTo(400);
        // OPS-14: run listing is a keyset page {items, nextBeforeId}; limit=1 returns a cursor.
        JsonNode runs = json(get(port, "/api/ops/reconciliation/runs?limit=200", ops.token(), null)
                .body());
        assertThat(runs.has("items")).isTrue();
        assertThat(runs.has("nextBeforeId")).isTrue();
        assertThat(get(port, "/api/ops/reconciliation/runs?limit=0", ops.token(), null)
                        .statusCode())
                .isEqualTo(400);

        // PAYMENT run without reachable channel fails explicitly (503) and the failed attempt is audited.
        HttpResponse<String> paymentRun =
                postJson(port, "/api/ops/reconciliation/runs", ops.token(), "{\"kind\":\"PAYMENT\"}");
        assertThat(paymentRun.statusCode()).isEqualTo(503);
        assertThat(json(paymentRun.body()).get("error").get("code").asText()).isEqualTo("PAYMENT_CHANNEL_UNAVAILABLE");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'RECON_RUN' AND actor_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%PAYMENT_CHANNEL_UNAVAILABLE%'",
                        Integer.class, Long.toString(ops.userId())))
                .isEqualTo(1);
    }

    private String insertHeldCase(long userId, long holdMicros, String holdStatus, String expiresExpr) {
        String requestId = newRequestId();
        insertChatRequest(requestId, userId, "HELD", "STREAMING", holdMicros);
        insertHold(requestId, userId, 0L, holdMicros, holdStatus, expiresExpr);
        return requestId;
    }

    private void insertChatRequest(String requestId, long userId, String settleStatus, String status, long holdMicros) {
        requestIds.add(requestId);
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, "
                        + "usage_source, prompt_tokens, completion_tokens, hold_micros, cost_micros, created_at, finished_at) "
                        + "VALUES (?, ?, 'recon-model', 0, ?, ?, ?, 10, 10, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                requestId,
                userId,
                status,
                settleStatus,
                "SETTLED".equals(settleStatus) ? "UPSTREAM" : null,
                holdMicros,
                "SETTLED".equals(settleStatus) ? holdMicros : null);
    }

    private void insertHold(
            String requestId, long userId, long subHold, long packHold, String status, String expiresExpr) {
        jdbc.update(
                "INSERT INTO holds (request_id, user_id, sub_hold_micros, pack_hold_micros, status, expires_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, " + expiresExpr + ", UTC_TIMESTAMP(3))",
                requestId,
                userId,
                subHold,
                packHold,
                status);
    }

    private static String newRequestId() {
        return "rc" + UUID.randomUUID().toString().replace("-", "").substring(0, 30);
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        userIds.add(userId);
        return new Session(userId, email, body.get("accessToken").asText());
    }

    private Session registerOps(String prefix) throws Exception {
        Session session = register(prefix);
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", session.userId());
        HttpResponse<String> login = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + session.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode body = json(login.body());
        assertThat(body.get("user").get("role").asText()).isEqualTo("OPS");
        return new Session(
                session.userId(), session.email(), body.get("accessToken").asText());
    }

    private long packBalance(long userId) {
        return jdbc.queryForObject("SELECT pack_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static JsonNode findItem(JsonNode items, String type, String note) {
        for (JsonNode item : items) {
            if (type.equals(item.get("type").asText())
                    && note.equals(item.get("note").asText())) {
                return item;
            }
        }
        return null;
    }

    private record Session(long userId, String email, String token) {}
}
