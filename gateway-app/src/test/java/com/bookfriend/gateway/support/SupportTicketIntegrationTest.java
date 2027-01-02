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

/** Reader dispute tickets: submit, ops queue (claim / reply / resolve / close), audit + notices. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportTicketIntegrationTest {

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
    void readerOpensTicketOpsRepliesResolvesAndEveryStepIsAuditedAndNotified() throws Exception {
        Session reader = register("ticket-reader");
        Session other = register("ticket-other");
        String requestId = newRequestId();
        insertChatRequest(requestId, reader.userId());
        String foreignRequestId = newRequestId();
        insertChatRequest(foreignRequestId, other.userId());

        // Validation: category, subject length, and ownership of the referenced request / order.
        assertThat(createTicket(reader, "WHATEVER", "扣费有疑问", "这笔扣费看不懂", null, null)
                        .statusCode())
                .isEqualTo(400);
        HttpResponse<String> shortSubject = createTicket(reader, "BILLING", "短", "这笔扣费看不懂", null, null);
        assertThat(shortSubject.statusCode()).isEqualTo(400);
        assertThat(json(shortSubject.body()).get("error").get("message").asText())
                .contains("标题长度");
        HttpResponse<String> foreignRequest =
                createTicket(reader, "BILLING", "扣费有疑问", "这笔扣费看不懂", foreignRequestId, null);
        assertThat(foreignRequest.statusCode()).isEqualTo(400);
        assertThat(json(foreignRequest.body()).get("error").get("message").asText())
                .contains("请求编号不存在");
        HttpResponse<String> unknownOrder =
                createTicket(reader, "BILLING", "扣费有疑问", "这笔扣费看不懂", null, "bfpay_does_not_exist");
        assertThat(unknownOrder.statusCode()).isEqualTo(400);
        assertThat(json(unknownOrder.body()).get("error").get("message").asText())
                .contains("订单号不存在");

        // Create with the reader's own metered reply pinned.
        HttpResponse<String> created =
                createTicket(reader, "BILLING", "这笔扣费看不懂", "12 月 31 日这条回答被扣了两次？", requestId, null);
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode ticket = json(created.body());
        String ticketNo = ticket.get("ticketNo").asText();
        assertThat(ticketNo).startsWith("btk_");
        assertThat(ticket.get("status").asText()).isEqualTo("OPEN");
        assertThat(ticket.get("requestId").asText()).isEqualTo(requestId);
        // SUP-3: the reader view omits internal identity/triage fields entirely.
        assertThat(ticket.has("userId")).isFalse();
        assertThat(ticket.has("userEmail")).isFalse();
        assertThat(ticket.has("triageRule")).isFalse();
        assertThat(ticket.has("assignedOpsId")).isFalse();
        assertThat(ticket.get("messages")).hasSize(1);
        assertThat(ticket.get("messages").get(0).get("authorRole").asText()).isEqualTo("READER");
        assertThat(ticket.get("messages").get(0).get("body").asText()).contains("扣了两次");

        // Ownership: another reader cannot list, read or reply; readers cannot use the ops queue.
        JsonNode mine = json(get(port, "/api/me/tickets?limit=10", reader.accessToken(), null)
                .body());
        assertThat(mine.get("items").findValuesAsText("ticketNo")).contains(ticketNo);
        assertThat(get(port, "/api/me/tickets/" + ticketNo, other.accessToken(), null)
                        .statusCode())
                .isEqualTo(404);
        assertThat(postJson(
                                port,
                                "/api/me/tickets/" + ticketNo + "/messages",
                                other.accessToken(),
                                "{\"body\":\"我也看看\"}")
                        .statusCode())
                .isEqualTo(404);
        assertThat(get(port, "/api/ops/tickets", reader.accessToken(), null).statusCode())
                .isEqualTo(403);

        // Ops queue: claim (idempotent, exclusive), reply (await auto claim), reader notice.
        Session ops = registerOps("ticket-ops");
        Session secondOps = registerOps("ticket-ops2");
        JsonNode queue = json(get(port, "/api/ops/tickets?status=OPEN&limit=50", ops.accessToken(), null)
                .body());
        JsonNode queued = null;
        for (JsonNode item : queue.get("items")) {
            if (ticketNo.equals(item.get("ticketNo").asText())) {
                queued = item;
            }
        }
        assertThat(queued).isNotNull();
        assertThat(queued.get("userEmail").asText()).isEqualTo(reader.email());
        assertThat(queued.get("userId").asLong()).isEqualTo(reader.userId());

        HttpResponse<String> claimed =
                postJson(port, "/api/ops/tickets/" + ticketNo + "/claim", ops.accessToken(), "{}");
        assertThat(claimed.statusCode()).isEqualTo(200);
        assertThat(json(claimed.body()).get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(json(claimed.body()).get("assignedOpsId").asLong()).isEqualTo(ops.userId());
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/claim", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(200);
        HttpResponse<String> stolen =
                postJson(port, "/api/ops/tickets/" + ticketNo + "/claim", secondOps.accessToken(), "{}");
        assertThat(stolen.statusCode()).isEqualTo(409);
        assertThat(json(stolen.body()).get("error").get("message").asText()).contains("其他运营");

        HttpResponse<String> replied = postJson(
                port,
                "/api/ops/tickets/" + ticketNo + "/messages",
                ops.accessToken(),
                "{\"body\":\"已核对：该请求预冻结后按实际用量结算，未重复扣费。\"}");
        assertThat(replied.statusCode()).isEqualTo(200);
        JsonNode afterReply = json(replied.body());
        assertThat(afterReply.get("messages")).hasSize(2);
        assertThat(afterReply.get("messages").get(1).get("authorRole").asText()).isEqualTo("OPS");
        assertThat(notificationCount(reader.userId(), "TICKET_REPLY")).isEqualTo(1);
        assertThat(notificationBody(reader.userId(), "TICKET_REPLY")).contains("已核对");

        // Reader pushes back while in progress: thread grows, status unchanged.
        HttpResponse<String> readerFollowUp = postJson(
                port,
                "/api/me/tickets/" + ticketNo + "/messages",
                reader.accessToken(),
                "{\"body\":\"那为什么预冻结金额比实扣大？\"}");
        assertThat(readerFollowUp.statusCode()).isEqualTo(200);
        assertThat(json(readerFollowUp.body()).get("messages")).hasSize(3);
        assertThat(json(readerFollowUp.body()).get("status").asText()).isEqualTo("IN_PROGRESS");

        // Ops resolves with a conclusion and a note; reader is notified with both.
        HttpResponse<String> resolved = postJson(
                port,
                "/api/ops/tickets/" + ticketNo + "/resolve",
                ops.accessToken(),
                "{\"resolution\":\"EXPLAINED\",\"note\":\"已说明计费规则：预冻结不等于实扣，本条按实际用量结算\"}");
        assertThat(resolved.statusCode()).isEqualTo(200);
        JsonNode resolvedView = json(resolved.body());
        assertThat(resolvedView.get("status").asText()).isEqualTo("RESOLVED");
        assertThat(resolvedView.get("resolution").asText()).isEqualTo("EXPLAINED");
        assertThat(resolvedView.get("resolutionNote").asText()).contains("预冻结不等于实扣");
        assertThat(resolvedView.get("resolvedAt").isNull()).isFalse();
        assertThat(notificationCount(reader.userId(), "TICKET_RESOLVED")).isEqualTo(1);
        assertThat(notificationBody(reader.userId(), "TICKET_RESOLVED"))
                .contains("已说明")
                .contains("预冻结不等于实扣");

        // Close. SUP-10: a reader may still reopen a CLOSED ticket inside the 24h grace window;
        // once that window has passed, reader/ops replies and claims are explicit conflicts.
        HttpResponse<String> closed =
                postJson(port, "/api/ops/tickets/" + ticketNo + "/close", ops.accessToken(), "{}");
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(json(closed.body()).get("status").asText()).isEqualTo("CLOSED");
        assertThat(json(closed.body()).get("closedAt").isNull()).isFalse();
        jdbc.update(
                "UPDATE support_tickets SET closed_at = ? WHERE ticket_no = ?",
                java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(25 * 3600L)),
                ticketNo);
        HttpResponse<String> afterClose = postJson(
                port, "/api/me/tickets/" + ticketNo + "/messages", reader.accessToken(), "{\"body\":\"还想再问一句\"}");
        assertThat(afterClose.statusCode()).isEqualTo(409);
        assertThat(json(afterClose.body()).get("error").get("message").asText()).contains("已结案");
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/messages", ops.accessToken(), "{\"body\":\"补充\"}")
                        .statusCode())
                .isEqualTo(409);
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/claim", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(409);
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/close", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(409);

        // Every ops action is in the audit log against the ticket number.
        List<String> actions = jdbc.queryForList(
                "SELECT action FROM audit_logs WHERE target_type = 'TICKET' AND target_id = ? ORDER BY id",
                String.class,
                ticketNo);
        assertThat(actions).contains("TICKET_CLAIMED", "TICKET_REPLIED", "TICKET_RESOLVED", "TICKET_CLOSED");
    }

    @Test
    void readerReplyReopensResolvedTicketAndOpenTicketLimitApplies() throws Exception {
        Session reader = register("ticket-reopen");
        Session ops = registerOps("ticket-reopen-ops");
        HttpResponse<String> created = createTicket(reader, "USAGE", "对账差异咨询", "我认为这条回答的 tokens 估算偏高。", null, null);
        assertThat(created.statusCode()).isEqualTo(201);
        String ticketNo = json(created.body()).get("ticketNo").asText();

        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"已核对账单，本条按估算 tokens 计费，明细见请求记录。\"}")
                        .statusCode())
                .isEqualTo(200);
        // Resolved is not final until closed: a reader follow-up reopens the same thread.
        HttpResponse<String> reopened = postJson(
                port,
                "/api/me/tickets/" + ticketNo + "/messages",
                reader.accessToken(),
                "{\"body\":\"我还是不认可这个估算方式，请再核对一次。\"}");
        assertThat(reopened.statusCode()).isEqualTo(200);
        JsonNode reopenedView = json(reopened.body());
        assertThat(reopenedView.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(reopenedView.get("resolution").isNull()).isTrue();
        assertThat(reopenedView.get("resolutionNote").isNull()).isTrue();
        assertThat(reopenedView.get("resolvedAt").isNull()).isTrue();
        // Ops can resolve again and only then close.
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"复核后维持原结论：按上游返回 usage 结算。\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/close", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(200);

        // Five open tickets per reader; the sixth is refused until one is resolved or closed.
        for (int index = 0; index < 5; index++) {
            HttpResponse<String> more =
                    createTicket(reader, "OTHER", "第 " + (index + 1) + " 个咨询", "关于产品使用的一条咨询。", null, null);
            assertThat(more.statusCode()).isEqualTo(201);
        }
        HttpResponse<String> overflow = createTicket(reader, "OTHER", "第六个咨询", "超出未结案工单上限的咨询。", null, null);
        assertThat(overflow.statusCode()).isEqualTo(409);
        assertThat(json(overflow.body()).get("error").get("message").asText()).contains("未结案的工单过多");
    }

    // ---------- helpers ----------

    private HttpResponse<String> createTicket(
            Session reader, String category, String subject, String description, String requestId, String orderNo)
            throws Exception {
        StringBuilder body = new StringBuilder("{\"category\":\"" + category + "\",\"subject\":\"" + subject
                + "\",\"description\":\"" + description + "\"");
        if (requestId != null) {
            body.append(",\"requestId\":\"").append(requestId).append("\"");
        }
        if (orderNo != null) {
            body.append(",\"orderNo\":\"").append(orderNo).append("\"");
        }
        body.append("}");
        return postJson(port, "/api/me/tickets", reader.accessToken(), body.toString());
    }

    private void insertChatRequest(String requestId, long userId) {
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, usage_source, "
                        + "prompt_tokens, completion_tokens, hold_micros, cost_micros, created_at, finished_at) "
                        + "VALUES (?, ?, 'bf-mock-1', 1, 'COMPLETED', 'SETTLED', 'UPSTREAM', 100, 20, 500, 500, ?, ?)",
                requestId,
                userId,
                Timestamp.from(Instant.now()),
                Timestamp.from(Instant.now()));
    }

    private int notificationCount(long userId, String kind) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = ?", Integer.class, userId, kind);
        return count == null ? 0 : count;
    }

    private String notificationBody(long userId, String kind) {
        return jdbc.queryForObject(
                "SELECT body FROM notifications WHERE user_id = ? AND kind = ? ORDER BY id DESC LIMIT 1",
                String.class,
                userId,
                kind);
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

    private static String newRequestId() {
        return "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
    }

    private record Session(long userId, String accessToken, String email) {}
}
