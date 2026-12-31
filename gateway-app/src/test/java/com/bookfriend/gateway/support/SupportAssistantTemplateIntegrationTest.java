package com.bookfriend.gateway.support;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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

/** Assistant without any model configured: template provider is always available and explicit. */
@Tag("integration")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bf.gateway.support.assistant.provider=template")
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportAssistantTemplateIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> createdUsers = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
    }

    @Test
    void templateProviderIsExplicitDegradedAndNeverSendsAnything() throws Exception {
        Session reader = register("tpl-reader");
        Session ops = registerOps("tpl-ops");
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, usage_source, "
                        + "prompt_tokens, completion_tokens, hold_micros, cost_micros, created_at, finished_at) "
                        + "VALUES (?, ?, 'bf-mock-1', 1, 'COMPLETED', 'SETTLED', 'UPSTREAM', 100, 20, 500, 500, ?, ?)",
                requestId,
                reader.userId(),
                Timestamp.from(Instant.now()),
                Timestamp.from(Instant.now()));
        JsonNode created = json(postJson(
                        port,
                        "/api/me/tickets",
                        reader.accessToken(),
                        "{\"category\":\"USAGE\",\"subject\":\"模板助手用例\",\"description\":\"请核对这条请求的用量与费用。\",\"requestId\":\""
                                + requestId + "\"}")
                .body());
        String ticketNo = created.get("ticketNo").asText();

        // Status is explicit about what is available.
        JsonNode status = json(get(port, "/api/ops/support/assistant/status", ops.accessToken(), null)
                .body());
        assertThat(status.get("provider").asText()).isEqualTo("template");
        assertThat(status.get("llmConfigured").asBoolean()).isFalse();
        assertThat(status.get("degraded").asBoolean()).isTrue();
        assertThat(status.get("reason").asText()).contains("模板");

        // Summary comes from the deterministic template and names the ticket and pinned request.
        JsonNode summary = assistant(ops, ticketNo, "SUMMARY");
        assertThat(summary.get("provider").asText()).isEqualTo("TEMPLATE");
        assertThat(summary.get("degraded").asBoolean()).isTrue();
        assertThat(summary.get("status").asText()).isEqualTo("OK");
        assertThat(summary.get("text").asText())
                .contains(ticketNo)
                .contains("USAGE")
                .contains(requestId);
        assertThat(summary.get("text").asText().length()).isLessThanOrEqualTo(120);
        assertThat(summary.get("evidenceRefs").toString()).contains("request:" + requestId);

        // Draft and action suggestion are structured and bounded.
        JsonNode draft = assistant(ops, ticketNo, "DRAFT");
        assertThat(draft.get("text").asText()).contains("您好").contains(requestId);
        assertThat(draft.get("text").asText().length()).isLessThanOrEqualTo(500);
        JsonNode actions = assistant(ops, ticketNo, "ACTIONS");
        assertThat(actions.get("actions").toString()).contains("EXPLAIN_BILLING");
        assertThat(actions.get("actions")).hasSize(1);

        // Actions for a ticket without any pinned fact ask for more info instead of guessing.
        String plainNo = json(postJson(
                                port,
                                "/api/me/tickets",
                                reader.accessToken(),
                                "{\"category\":\"OTHER\",\"subject\":\"没有关联信息\",\"description\":\"只是随口问一句，没有任何订单或请求编号。\"}")
                        .body())
                .get("ticketNo")
                .asText();
        assertThat(assistant(ops, plainNo, "ACTIONS").get("actions").toString()).contains("REQUEST_MORE_INFO");

        // Nothing was sent to the reader: generations never create replies or notifications.
        assertThat(notificationCount(reader.userId(), "TICKET_REPLY")).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM support_ticket_messages WHERE ticket_id = "
                                + "(SELECT id FROM support_tickets WHERE ticket_no = ?)",
                        Integer.class,
                        ticketNo))
                .isEqualTo(1);

        // Run history is recorded with provider and output.
        JsonNode runs = json(get(port, "/api/ops/tickets/" + ticketNo + "/assistant/runs", ops.accessToken(), null)
                .body());
        assertThat(runs).hasSize(3);
        for (JsonNode run : runs) {
            assertThat(run.get("provider").asText()).isEqualTo("TEMPLATE");
            assertThat(run.get("status").asText()).isEqualTo("OK");
            assertThat(run.get("degraded").asBoolean()).isTrue();
            assertThat(run.get("outputJson").asText()).isNotBlank();
        }

        // Guards: unknown kind 400, missing ticket 404, reader 403, closed ticket 409.
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/assistant",
                                ops.accessToken(),
                                "{\"kind\":\"WHATEVER\"}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/btk_missing3/assistant",
                                ops.accessToken(),
                                "{\"kind\":\"SUMMARY\"}")
                        .statusCode())
                .isEqualTo(404);
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/assistant",
                                reader.accessToken(),
                                "{\"kind\":\"SUMMARY\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + plainNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"已说明，无需进一步处理。\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(port, "/api/ops/tickets/" + plainNo + "/close", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + plainNo + "/assistant",
                                ops.accessToken(),
                                "{\"kind\":\"SUMMARY\"}")
                        .statusCode())
                .isEqualTo(409);
    }

    private JsonNode assistant(Session ops, String ticketNo, String kind) throws Exception {
        HttpResponse<String> response = postJson(
                port, "/api/ops/tickets/" + ticketNo + "/assistant", ops.accessToken(), "{\"kind\":\"" + kind + "\"}");
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response.body());
    }

    private int notificationCount(long userId, String kind) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = ?", Integer.class, userId, kind);
        return count == null ? 0 : count;
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        createdUsers.add(userId);
        return new Session(userId, body.get("accessToken").asText(), email);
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
        return new Session(
                session.userId(), json(login.body()).get("accessToken").asText(), session.email());
    }

    private record Session(long userId, String accessToken, String email) {}
}
