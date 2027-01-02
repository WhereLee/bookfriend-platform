package com.bookfriend.gateway.admin;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.support.DbCleanup;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * D1 / D2 (AUTH-3, SUP-2, OPS-5): ops scope tiers (ADMIN/FINANCE/SUPPORT/AUDITOR) and the
 * four-eyes approval flow for large wallet adjustments.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class OpsScopeApprovalIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> userIds = new ArrayList<>();
    private final List<String> outboxAggs = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String agg : outboxAggs) {
            jdbc.update("DELETE FROM outbox_events WHERE aggregate_type = 'TEST_AGG' AND aggregate_id = ?", agg);
        }
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM ops_approvals WHERE requester_id = ? OR approver_id = ?", userId, userId);
            jdbc.update("DELETE FROM audit_logs WHERE actor_id = ?", Long.toString(userId));
            DbCleanup.deleteUser(jdbc, userId);
        }
    }

    @Test
    void auditorIsReadOnlyAndScopesGateFinanceWrites() throws Exception {
        Session reader = register("scope-reader");
        Session auditor = registerOps("scope-auditor", "AUDITOR");
        Session support = registerOps("scope-support", "SUPPORT");
        Session admin = registerOps("scope-admin", "ADMIN");

        // AUDITOR may read ops data but never write.
        assertThat(get(port, "/api/ops/orders", auditor.token(), null).statusCode())
                .isEqualTo(200);
        String small = "{\"userId\":" + reader.userId()
                + ",\"bucket\":\"PACK\",\"amountMicros\":1000,\"reason\":\"scope test\"}";
        HttpResponse<String> auditorWrite = postJson(
                port,
                "/api/ops/wallet-adjustments",
                auditor.token(),
                small,
                Map.of("Idempotency-Key", "scope-" + unique()));
        assertThat(auditorWrite.statusCode()).isEqualTo(403);
        assertThat(json(auditorWrite.body()).get("error").get("code").asText()).isEqualTo("FORBIDDEN");

        // SUPPORT scope passes the read-only guard but is refused by the FINANCE/ADMIN scope check.
        HttpResponse<String> supportWrite = postJson(
                port,
                "/api/ops/wallet-adjustments",
                support.token(),
                small,
                Map.of("Idempotency-Key", "scope-" + unique()));
        assertThat(supportWrite.statusCode()).isEqualTo(403);

        // ADMIN keeps direct access to small adjustments.
        HttpResponse<String> adminWrite = postJson(
                port,
                "/api/ops/wallet-adjustments",
                admin.token(),
                small,
                Map.of("Idempotency-Key", "scope-" + unique()));
        assertThat(adminWrite.statusCode()).isEqualTo(201);
        assertThat(json(adminWrite.body()).get("approvalStatus").asText()).isEqualTo("APPLIED");
        assertThat(packBalance(reader.userId())).isEqualTo(1000L);
    }

    @Test
    void largeAdjustmentNeedsSecondOperatorApproval() throws Exception {
        Session reader = register("appr-reader");
        Session admin = registerOps("appr-admin", "ADMIN");
        Session finance = registerOps("appr-fin", "FINANCE");
        Session auditor = registerOps("appr-aud", "AUDITOR");

        // 60,000,000 micros (>= the 50,000,000 approval threshold) is only requested, not booked.
        String big = "{\"userId\":" + reader.userId()
                + ",\"bucket\":\"PACK\",\"amountMicros\":60000000,\"reason\":\"大额补偿\"}";
        HttpResponse<String> created = postJson(
                port, "/api/ops/wallet-adjustments", admin.token(), big, Map.of("Idempotency-Key", "appr-" + unique()));
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode pending = json(created.body());
        assertThat(pending.get("approvalStatus").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(pending.get("entryGroup").isNull()).isTrue();
        long approvalId = pending.get("approvalId").asLong();
        assertThat(packBalance(reader.userId())).isZero();

        // Four-eyes: the applicant can never approve their own request.
        HttpResponse<String> selfApproval =
                postJson(port, "/api/ops/approvals/" + approvalId + "/approve", admin.token(), "{}");
        assertThat(selfApproval.statusCode()).isEqualTo(403);
        assertThat(packBalance(reader.userId())).isZero();

        // A different FINANCE operator approves -> the adjustment is booked exactly once.
        HttpResponse<String> approved =
                postJson(port, "/api/ops/approvals/" + approvalId + "/approve", finance.token(), "{}");
        assertThat(approved.statusCode()).isEqualTo(200);
        assertThat(json(approved.body()).get("approvalStatus").asText()).isEqualTo("APPROVED");
        assertThat(json(approved.body()).get("entryGroup").asText()).hasSize(32);
        assertThat(packBalance(reader.userId())).isEqualTo(60_000_000L);
        assertThat(postJson(port, "/api/ops/approvals/" + approvalId + "/approve", finance.token(), "{}")
                        .statusCode())
                .isEqualTo(409);

        // Rejection path leaves the wallet untouched and cannot be approved afterwards.
        HttpResponse<String> second = postJson(
                port,
                "/api/ops/wallet-adjustments",
                admin.token(),
                big.replace("60000000", "70000000"),
                Map.of("Idempotency-Key", "appr-" + unique()));
        long secondId = json(second.body()).get("approvalId").asLong();
        HttpResponse<String> rejected =
                postJson(port, "/api/ops/approvals/" + secondId + "/reject", finance.token(), "{}");
        assertThat(rejected.statusCode()).isEqualTo(200);
        assertThat(json(rejected.body()).get("status").asText()).isEqualTo("REJECTED");
        assertThat(packBalance(reader.userId())).isEqualTo(60_000_000L);
        assertThat(postJson(port, "/api/ops/approvals/" + secondId + "/approve", finance.token(), "{}")
                        .statusCode())
                .isEqualTo(409);

        // AUDITOR can list approvals but cannot approve; a reader is refused by the role check.
        assertThat(get(port, "/api/ops/approvals", auditor.token(), null).statusCode())
                .isEqualTo(200);
        assertThat(postJson(port, "/api/ops/approvals/" + secondId + "/approve", auditor.token(), "{}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(created.body()).contains("PENDING_APPROVAL");
    }

    @Test
    void failedOutboxEventsCanBeListedAndReplayedByAdminOnly() throws Exception {
        Session admin = registerOps("outbox-admin", "ADMIN");
        Session auditor = registerOps("outbox-aud", "AUDITOR");
        String agg = "outbox-" + unique();
        outboxAggs.add(agg);
        jdbc.update(
                "INSERT INTO outbox_events (event_type, aggregate_type, aggregate_id, payload_json, status, attempts,"
                        + " last_error, next_attempt_at, created_at) VALUES ('TEST_EVENT', 'TEST_AGG', ?,"
                        + " JSON_OBJECT('k', 'v'), 'FAILED', 10, 'boom', NOW(3), NOW(3))",
                agg);
        Long id = jdbc.queryForObject(
                "SELECT id FROM outbox_events WHERE aggregate_type = 'TEST_AGG' AND aggregate_id = ?", Long.class, agg);

        HttpResponse<String> list = get(port, "/api/ops/outbox?status=FAILED&limit=200", auditor.token(), null);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains(agg);

        // AUDITOR may read the dead-letter view but cannot replay
        assertThat(postJson(port, "/api/ops/outbox/" + id + "/replay", auditor.token(), "{}")
                        .statusCode())
                .isEqualTo(403);

        HttpResponse<String> replay = postJson(port, "/api/ops/outbox/" + id + "/replay", admin.token(), "{}");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json(replay.body()).get("status").asText()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, id))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, id))
                .isEqualTo("PENDING");
        assertThat(postJson(port, "/api/ops/outbox/" + id + "/replay", admin.token(), "{}")
                        .statusCode())
                .isEqualTo(409);
    }

    private long packBalance(long userId) {
        Long value =
                jdbc.queryForObject("SELECT pack_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId);
        return value == null ? 0L : value;
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        userIds.add(userId);
        return new Session(
                userId,
                email,
                body.get("accessToken").asText(),
                body.get("refreshToken").asText());
    }

    private Session registerOps(String prefix, String scope) throws Exception {
        Session session = register(prefix);
        jdbc.update("UPDATE users SET role = 'OPS', ops_scope = ? WHERE id = ?", scope, session.userId());
        HttpResponse<String> login = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + session.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode body = json(login.body());
        assertThat(body.get("user").get("role").asText()).isEqualTo("OPS");
        return new Session(
                session.userId(),
                session.email(),
                body.get("accessToken").asText(),
                body.get("refreshToken").asText());
    }

    private static String unique() {
        return UUID.randomUUID().toString().substring(0, 10);
    }

    private record Session(long userId, String email, String token, String refreshToken) {}
}
