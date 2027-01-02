package com.bookfriend.gateway.support;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.support.service.SupportSlaService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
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
 * L1 deterministic intelligence: triage rules and duplicate hint, ops retriage, staff dispatch /
 * release / auto-assign, escalation back to the pool, evidence pack scoping and metrics.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportTriageDispatchIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    SupportSlaService slaService;

    private final List<Long> createdUsers = new ArrayList<>();
    private final List<String> createdTickets = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String ticketNo : createdTickets) {
            jdbc.update(
                    "DELETE FROM outbound_messages WHERE template = 'SUPPORT_SLA_BREACH' AND body LIKE ?",
                    "%" + ticketNo + "%");
        }
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
    }

    // ---------- triage / retriage ----------

    @Test
    void triagePriorityTagsDuplicateHintAndOpsRetriageAreDeterministicAndAudited() throws Exception {
        Session reader = register("triage-reader");
        Session ops = registerOps("triage-ops");
        String requestId = newRequestId();
        insertChatRequest(requestId, reader.userId());

        // Pinned request -> P1/PINNED_REQUEST + REQUEST_DISPUTE tag; the word 退款 adds REFUND_REQUEST.
        JsonNode first = createTicket(reader, "USAGE", "这条回答扣费有疑问", "我想申请退款，这条回答是不是扣多了？", requestId, null);
        String firstNo = first.get("ticketNo").asText();
        // SUP-3: the reader view never carries internal triage fields; ops sees them.
        assertThat(first.has("priority")).isFalse();
        assertThat(first.has("prioritySource")).isFalse();
        assertThat(first.has("triageRule")).isFalse();
        assertThat(first.has("possibleDuplicateOf")).isFalse();
        assertThat(first.has("tags")).isFalse();
        assertThat(first.has("refundNo")).isFalse();
        assertThat(first.has("escalatedAt")).isFalse();
        assertThat(first.has("reopenCount")).isFalse();
        JsonNode firstOps = json(get(port, "/api/ops/tickets/" + firstNo, ops.accessToken(), null)
                .body());
        assertThat(firstOps.get("priority").asText()).isEqualTo("P1");
        assertThat(firstOps.get("prioritySource").asText()).isEqualTo("RULE");
        assertThat(firstOps.get("triageRule").asText()).isEqualTo("PINNED_REQUEST");
        assertThat(firstOps.get("tags").toString()).contains("REQUEST_DISPUTE").contains("REFUND_REQUEST");
        assertThat(firstOps.get("possibleDuplicateOf").isNull()).isTrue();

        // Same reader, same category, same pinned request within 24h -> duplicate hint only.
        JsonNode second = createTicket(reader, "USAGE", "同一笔请求再问一次", "同一条请求还是不明白。", requestId, null);
        String secondNo = second.get("ticketNo").asText();
        assertThat(json(get(port, "/api/ops/tickets/" + secondNo, ops.accessToken(), null)
                                .body())
                        .get("possibleDuplicateOf")
                        .asText())
                .isEqualTo(firstNo);

        // Plain billing -> P1/CATEGORY_BILLING; plain other -> P3/CATEGORY_OTHER.
        JsonNode billing = createTicket(reader, "BILLING", "账单看不懂", "这周账单金额和预期不一致。", null, null);
        String billingNo = billing.get("ticketNo").asText();
        JsonNode billingOps = json(get(port, "/api/ops/tickets/" + billingNo, ops.accessToken(), null)
                .body());
        assertThat(billingOps.get("priority").asText()).isEqualTo("P1");
        assertThat(billingOps.get("triageRule").asText()).isEqualTo("CATEGORY_BILLING");

        // Ops retriage flips priority_source to OPS and writes an audit row; readers cannot call it.
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + billingNo + "/retriage",
                                reader.accessToken(),
                                "{\"priority\":\"P2\"}")
                        .statusCode())
                .isEqualTo(403);
        HttpResponse<String> invalidPriority = postJson(
                port, "/api/ops/tickets/" + billingNo + "/retriage", ops.accessToken(), "{\"priority\":\"P9\"}");
        assertThat(invalidPriority.statusCode()).isEqualTo(400);
        HttpResponse<String> retriaged = postJson(
                port,
                "/api/ops/tickets/" + billingNo + "/retriage",
                ops.accessToken(),
                "{\"category\":\"OTHER\",\"priority\":\"P3\",\"tags\":\"vip,重新核对\"}");
        assertThat(retriaged.statusCode()).isEqualTo(200);
        JsonNode retriagedView = json(retriaged.body());
        assertThat(retriagedView.get("priority").asText()).isEqualTo("P3");
        assertThat(retriagedView.get("prioritySource").asText()).isEqualTo("OPS");
        assertThat(retriagedView.get("category").asText()).isEqualTo("OTHER");
        assertThat(retriagedView.get("tags").toString()).contains("VIP").contains("重新核对");
        assertThat(jdbc.queryForList(
                        "SELECT action FROM audit_logs WHERE target_type = 'TICKET' AND target_id = ? ORDER BY id",
                        String.class,
                        billingNo))
                .contains("TICKET_RETRIAGED");
        // unknown fields / unknown ticket
        assertThat(postJson(port, "/api/ops/tickets/btk_missing1/retriage", ops.accessToken(), "{\"priority\":\"P2\"}")
                        .statusCode())
                .isEqualTo(404);
        assertThat(secondNo).isNotEqualTo(firstNo);
    }

    // ---------- staff / dispatch / escalation ----------

    @Test
    void staffDispatchReleaseAutoAssignCapacityAndEscalationBackToPool() throws Exception {
        Session reader = register("disp-reader");
        Session opsA = registerOps("disp-opsA");
        Session opsB = registerOps("disp-opsB");
        Session opsC = registerOps("disp-opsC");
        Session plain = register("disp-user");

        // Only OPS accounts can become staff.
        assertThat(postJson(
                                port,
                                "/api/ops/staff",
                                opsA.accessToken(),
                                "{\"userId\":" + plain.userId() + ",\"displayName\":\"普通用户\"}")
                        .statusCode())
                .isEqualTo(400);
        long staffA = upsertStaff(opsA, opsA.userId(), "小王", "BILLING,USAGE", 1, true);
        long staffB = upsertStaff(opsA, opsB.userId(), "小李", "USAGE", 20, true);
        long staffC = upsertStaff(opsA, opsC.userId(), "小赵", "", 20, false);

        // Suggestions rank eligible staff first and explain why the others are not eligible.
        JsonNode suggest = json(get(port, "/api/ops/staff/suggest?category=BILLING", opsA.accessToken(), null)
                .body());
        JsonNode candidates = suggest.get("candidates");
        assertThat(candidates).isNotEmpty();
        JsonNode top = null;
        JsonNode c = null;
        for (JsonNode item : candidates) {
            if (item.get("staffId").asLong() == staffA) {
                top = item;
            }
            if (item.get("staffId").asLong() == staffC) {
                c = item;
            }
            if (item.get("staffId").asLong() == staffB) {
                assertThat(item.get("eligible").asBoolean()).isFalse();
                assertThat(item.get("reason").asText()).contains("类别");
            }
        }
        assertThat(top).isNotNull();
        assertThat(top.get("eligible").asBoolean()).isTrue();
        assertThat(c).isNotNull();
        assertThat(c.get("reason").asText()).contains("值班");

        // Manual assign: ticket becomes IN_PROGRESS, staff display name is exposed, reader never sees ops id.
        String firstNo = createTicket(reader, "USAGE", "用量问题一", "这条请求的用量是怎么算的？", null, null)
                .get("ticketNo")
                .asText();
        HttpResponse<String> assigned = postJson(
                port, "/api/ops/tickets/" + firstNo + "/assign", opsA.accessToken(), "{\"staffId\":" + staffA + "}");
        assertThat(assigned.statusCode()).isEqualTo(200);
        JsonNode assignedView = json(assigned.body());
        assertThat(assignedView.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(assignedView.get("assignedOpsId").asLong()).isEqualTo(opsA.userId());
        assertThat(assignedView.get("staffName").asText()).isEqualTo("小王");
        assertThat(assignedView.get("assignedAt").isNull()).isFalse();
        JsonNode readerView = json(get(port, "/api/me/tickets/" + firstNo, reader.accessToken(), null)
                .body());
        // SUP-3: reader view hides the assignee id entirely and only exposes the display name.
        assertThat(readerView.has("assignedOpsId")).isFalse();
        assertThat(readerView.get("staffName").asText()).isEqualTo("小王");
        assertThat(jdbc.queryForList(
                        "SELECT action FROM audit_logs WHERE target_type = 'TICKET' AND target_id = ?",
                        String.class,
                        firstNo))
                .contains("TICKET_ASSIGNED");
        // Assigning an offline staff member is refused.
        String secondNo = createTicket(reader, "USAGE", "用量问题二", "另一条请求的用量想核对。", null, null)
                .get("ticketNo")
                .asText();
        HttpResponse<String> offline = postJson(
                port, "/api/ops/tickets/" + secondNo + "/assign", opsA.accessToken(), "{\"staffId\":" + staffC + "}");
        assertThat(offline.statusCode()).isEqualTo(409);
        assertThat(json(offline.body()).get("error").get("message").asText()).contains("未值班");
        // A is at capacity (maxOpen 1) -> manual assign refused; auto-assign picks B instead.
        HttpResponse<String> full = postJson(
                port, "/api/ops/tickets/" + secondNo + "/assign", opsA.accessToken(), "{\"staffId\":" + staffA + "}");
        assertThat(full.statusCode()).isEqualTo(409);
        assertThat(json(full.body()).get("error").get("message").asText()).contains("上限");
        HttpResponse<String> auto =
                postJson(port, "/api/ops/tickets/" + secondNo + "/auto-assign", opsA.accessToken(), "{}");
        assertThat(auto.statusCode()).isEqualTo(200);
        assertThat(json(auto.body()).get("assignedOpsId").asLong()).isEqualTo(opsB.userId());
        assertThat(json(auto.body()).get("staffName").asText()).isEqualTo("小李");

        // Release returns the ticket to the shared pool; releasing again conflicts.
        HttpResponse<String> released =
                postJson(port, "/api/ops/tickets/" + secondNo + "/release", opsB.accessToken(), "{}");
        assertThat(released.statusCode()).isEqualTo(200);
        assertThat(json(released.body()).get("status").asText()).isEqualTo("OPEN");
        assertThat(json(released.body()).get("assignedOpsId").isNull()).isTrue();
        assertThat(postJson(port, "/api/ops/tickets/" + secondNo + "/release", opsB.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(409);
        assertThat(jdbc.queryForList(
                        "SELECT action FROM audit_logs WHERE target_type = 'TICKET' AND target_id = ?",
                        String.class,
                        secondNo))
                .contains("TICKET_ASSIGNED", "TICKET_RELEASED");

        // Escalation: an assigned ticket that breaches first response without any reply goes back to the pool.
        String thirdNo = createTicket(reader, "USAGE", "用量问题三", "第三条请求的用量也要核对。", null, null)
                .get("ticketNo")
                .asText();
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + thirdNo + "/assign",
                                opsA.accessToken(),
                                "{\"staffId\":" + staffB + "}")
                        .statusCode())
                .isEqualTo(200);
        jdbc.update(
                "UPDATE support_tickets SET first_response_due_at = ? WHERE ticket_no = ?",
                Timestamp.from(Instant.now().minusSeconds(120)),
                thirdNo);
        slaService.scan();
        Map<String, Object> escalated = jdbc.queryForMap(
                "SELECT status, assigned_ops_id, escalated_at, first_response_breached_at FROM support_tickets WHERE ticket_no = ?",
                thirdNo);
        assertThat(escalated.get("status")).isEqualTo("OPEN");
        assertThat(escalated.get("assigned_ops_id")).isNull();
        assertThat(escalated.get("escalated_at")).isNotNull();
        assertThat(escalated.get("first_response_breached_at")).isNotNull();
        Integer alerts = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbound_messages WHERE template = 'SUPPORT_SLA_BREACH' AND body LIKE ?",
                Integer.class,
                "%" + thirdNo + "%");
        assertThat(alerts).isEqualTo(1);

        // With nobody eligible any more (all staff off duty or full), auto-assign is an explicit 409.
        upsertStaff(opsA, opsA.userId(), "小王", "", 1, false);
        upsertStaff(opsA, opsB.userId(), "小李", "", 20, false);
        String fourthNo = createTicket(reader, "OTHER", "咨询一下", "还有一个使用问题想咨询。", null, null)
                .get("ticketNo")
                .asText();
        HttpResponse<String> none =
                postJson(port, "/api/ops/tickets/" + fourthNo + "/auto-assign", opsA.accessToken(), "{}");
        assertThat(none.statusCode()).isEqualTo(409);
        assertThat(json(none.body()).get("error").get("message").asText()).contains("没有可派发");
    }

    // ---------- evidence pack ----------

    @Test
    void evidencePackIsScopedToTheOwningReaderAndCarriesRefs() throws Exception {
        Session reader = register("ev-reader");
        Session other = register("ev-other");
        Session ops = registerOps("ev-ops");
        String requestId = newRequestId();
        insertChatRequest(requestId, reader.userId());
        String otherRequest = newRequestId();
        insertChatRequest(otherRequest, other.userId());

        createTicket(reader, "OTHER", "历史工单不会串号", "这是这位读者之前的另一张工单。", null, null);
        JsonNode ticket = createTicket(reader, "USAGE", "核对这条请求", "这条请求的模型与费用请帮我核对。", requestId, null);
        String ticketNo = ticket.get("ticketNo").asText();

        HttpResponse<String> evidenceResponse =
                get(port, "/api/ops/tickets/" + ticketNo + "/evidence", ops.accessToken(), null);
        assertThat(evidenceResponse.statusCode()).isEqualTo(200);
        JsonNode evidence = json(evidenceResponse.body());
        assertThat(evidence.get("ticketNo").asText()).isEqualTo(ticketNo);
        assertThat(evidence.get("request").get("requestId").asText()).isEqualTo(requestId);
        assertThat(evidence.get("request").get("model").asText()).isEqualTo("bf-mock-1");
        assertThat(evidence.get("order").isNull()).isTrue();
        assertThat(evidence.get("relatedTickets")).hasSize(1);
        assertThat(evidence.get("relatedTickets").get(0).get("subject").asText())
                .contains("历史工单");
        String refs = evidence.get("evidenceRefs").toString();
        assertThat(refs).contains("request:" + requestId);
        assertThat(refs).doesNotContain(otherRequest);
        assertThat(evidenceResponse.body()).doesNotContain(other.email()).doesNotContain("ev-other");

        assertThat(get(port, "/api/ops/tickets/" + ticketNo + "/evidence", reader.accessToken(), null)
                        .statusCode())
                .isEqualTo(403);
        assertThat(get(port, "/api/ops/tickets/btk_missing2/evidence", ops.accessToken(), null)
                        .statusCode())
                .isEqualTo(404);
    }

    // ---------- metrics ----------

    @Test
    void metricsExposeQueueLoadsMediansRatesAndKbCounters() throws Exception {
        Session reader = register("metrics-reader");
        Session ops = registerOps("metrics-ops");
        String ticketNo = createTicket(reader, "OTHER", "指标用例工单", "用于验证工单指标聚合。", null, null)
                .get("ticketNo")
                .asText();
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/messages",
                                ops.accessToken(),
                                "{\"body\":\"已收到，正在核对。\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"已说明，无需后续处理。\"}")
                        .statusCode())
                .isEqualTo(200);

        HttpResponse<String> response = get(port, "/api/ops/support/metrics", ops.accessToken(), null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode metrics = json(response.body());
        assertThat(metrics.get("openCount").isInt()).isTrue();
        assertThat(metrics.get("unclaimedCount").isInt()).isTrue();
        assertThat(metrics.get("unclaimedOverdue").isInt()).isTrue();
        assertThat(metrics.get("firstResponseMedianMinutes").isNull()).isFalse();
        assertThat(metrics.get("resolveMedianMinutes").isNull()).isFalse();
        assertThat(metrics.get("firstResponseMetRate").asDouble()).isBetween(0.0, 1.0);
        assertThat(metrics.get("resolveMetRate").asDouble()).isBetween(0.0, 1.0);
        assertThat(metrics.get("reopenRate").asDouble()).isBetween(0.0, 1.0);
        assertThat(metrics.get("kbHelpfulCount").isInt()).isTrue();
        assertThat(metrics.get("kbUnhelpfulCount").isInt()).isTrue();
        assertThat(metrics.get("ratedCount").isInt()).isTrue();
        assertThat(get(port, "/api/ops/support/metrics", reader.accessToken(), null)
                        .statusCode())
                .isEqualTo(403);
    }

    // ---------- helpers ----------

    private long upsertStaff(Session ops, long userId, String name, String categories, int maxOpen, boolean onDuty)
            throws Exception {
        HttpResponse<String> response = postJson(
                port,
                "/api/ops/staff",
                ops.accessToken(),
                "{\"userId\":" + userId + ",\"displayName\":\"" + name + "\",\"categories\":\"" + categories
                        + "\",\"maxOpen\":" + maxOpen + ",\"onDuty\":" + onDuty + "}");
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode staff = json(response.body());
        assertThat(jdbc.queryForObject(
                        "SELECT action FROM audit_logs WHERE target_type = 'STAFF' AND target_id = ? ORDER BY id DESC LIMIT 1",
                        String.class,
                        String.valueOf(userId)))
                .isEqualTo("STAFF_UPSERTED");
        return staff.get("id").asLong();
    }

    private JsonNode createTicket(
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
        HttpResponse<String> response = postJson(port, "/api/me/tickets", reader.accessToken(), body.toString());
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode ticket = json(response.body());
        createdTickets.add(ticket.get("ticketNo").asText());
        return ticket;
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
