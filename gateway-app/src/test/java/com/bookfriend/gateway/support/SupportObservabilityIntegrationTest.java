package com.bookfriend.gateway.support;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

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

/**
 * Observability round: assistant adoption/edit/fallback metrics, ticket timeline (ops sees
 * operators, readers see a masked subset without internal dispatch/triage), and KB deflection
 * analytics ("helpful" vote with no follow-up ticket inside the window).
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportObservabilityIntegrationTest {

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
    void assistantMetricsAndTicketTimelineRespectAudience() throws Exception {
        Session reader = register("obs-reader");
        Session other = register("obs-other");
        Session ops = registerOps("obs-ops");

        JsonNode before = metrics(ops).get("assistant");
        int baseRuns = before.get("runs").asInt();
        int baseDraft = before.get("draftRuns").asInt();
        int baseOk = before.get("okRuns").asInt();
        int baseFallback = before.get("fallbackRuns").asInt();
        int baseAdopted = before.get("adoptedDrafts").asInt();
        int baseVerbatim = before.get("verbatimAdoptions").asInt();
        int baseEdited = before.get("editedAdoptions").asInt();

        String ticketNo = createTicket(reader, "OTHER", "观测性联调工单", "请核对这条工单的处理过程、时间线与助手草稿采用情况。");
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/claim", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(200);

        JsonNode summary = assistant(ops, ticketNo, "SUMMARY");
        assertThat(summary.get("status").asText()).isEqualTo("OK");
        JsonNode draft = assistant(ops, ticketNo, "DRAFT");
        long draftRunId = draft.get("runId").asLong();
        String draftText = draft.get("text").asText();

        // 1) adopt the draft verbatim
        HttpResponse<String> verbatimReply = postJson(
                port,
                "/api/ops/tickets/" + ticketNo + "/messages",
                ops.accessToken(),
                "{\"body\":\"" + escapeJson(draftText) + "\",\"assistantRunId\":" + draftRunId + "}");
        assertThat(verbatimReply.statusCode()).isEqualTo(200);

        // 2) adopt a second draft after editing the text
        JsonNode draft2 = assistant(ops, ticketNo, "DRAFT");
        long draft2RunId = draft2.get("runId").asLong();
        String editedBody = "补充说明：" + draft2.get("text").asText();
        HttpResponse<String> editedReply = postJson(
                port,
                "/api/ops/tickets/" + ticketNo + "/messages",
                ops.accessToken(),
                "{\"body\":\"" + escapeJson(editedBody) + "\",\"assistantRunId\":" + draft2RunId + "}");
        assertThat(editedReply.statusCode()).isEqualTo(200);

        // 3) a FALLBACK run row verifies fallback aggregation without a live LLM endpoint
        Long ticketId = jdbc.queryForObject("SELECT id FROM support_tickets WHERE ticket_no = ?", Long.class, ticketNo);
        jdbc.update(
                "INSERT INTO assistant_runs (ticket_id, kind, provider, model, degraded, evidence_refs, "
                        + "output_json, status, latency_ms, created_by, created_at) VALUES (?, 'SUMMARY', "
                        + "'TEMPLATE', NULL, 1, '[]', '{\"text\":\"fallback\",\"actions\":[]}', 'FALLBACK', 120, ?, ?)",
                ticketId,
                ops.userId(),
                Timestamp.from(Instant.now()));

        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"已说明处理过程，无需退款。\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(
                                port,
                                "/api/me/tickets/" + ticketNo + "/satisfaction",
                                reader.accessToken(),
                                "{\"satisfied\":true,\"note\":\"过程清楚\"}")
                        .statusCode())
                .isEqualTo(200);

        JsonNode after = metrics(ops).get("assistant");
        assertThat(after.get("runs").asInt()).isEqualTo(baseRuns + 4);
        assertThat(after.get("draftRuns").asInt()).isEqualTo(baseDraft + 2);
        assertThat(after.get("okRuns").asInt()).isEqualTo(baseOk + 3);
        assertThat(after.get("fallbackRuns").asInt()).isEqualTo(baseFallback + 1);
        assertThat(after.get("fallbackRate").isNull()).isFalse();
        assertThat(after.get("adoptedDrafts").asInt()).isEqualTo(baseAdopted + 2);
        assertThat(after.get("verbatimAdoptions").asInt()).isEqualTo(baseVerbatim + 1);
        assertThat(after.get("editedAdoptions").asInt()).isEqualTo(baseEdited + 1);
        int adoptedAll = after.get("adoptedDrafts").asInt();
        int draftAll = after.get("draftRuns").asInt();
        assertThat(after.get("adoptionRate").asDouble()).isCloseTo((double) adoptedAll / draftAll, within(0.0001));
        assertThat(after.get("editRate").asDouble())
                .isCloseTo((double) after.get("editedAdoptions").asInt() / adoptedAll, within(0.0001));
        assertThat(after.get("avgLatencyMs").isNull()).isFalse();
        assertThat(after.get("avgLatencyMs").asDouble()).isGreaterThanOrEqualTo(0.0);

        // Ops timeline: full success audit trail with operator identity.
        HttpResponse<String> opsTimeline =
                get(port, "/api/ops/tickets/" + ticketNo + "/timeline", ops.accessToken(), null);
        assertThat(opsTimeline.statusCode()).isEqualTo(200);
        JsonNode opsItems = json(opsTimeline.body()).get("items");
        List<String> opsActions = new ArrayList<>();
        for (JsonNode item : opsItems) {
            opsActions.add(item.get("action").asText());
        }
        assertThat(opsActions)
                .containsSequence(
                        "TICKET_CREATED", "TICKET_CLAIMED", "TICKET_REPLIED", "TICKET_REPLIED", "TICKET_RESOLVED");
        assertThat(opsActions).contains("TICKET_RATED");
        assertThat(opsTimeline.body())
                .contains(ops.email())
                .contains("工作人员认领")
                .contains("给出处理结论")
                .contains("读者评价");

        // Reader timeline: visible subset only, generic staff name, no operator email / id.
        HttpResponse<String> readerTimeline =
                get(port, "/api/me/tickets/" + ticketNo + "/timeline", reader.accessToken(), null);
        assertThat(readerTimeline.statusCode()).isEqualTo(200);
        JsonNode readerItems = json(readerTimeline.body()).get("items");
        List<String> readerActions = new ArrayList<>();
        for (JsonNode item : readerItems) {
            readerActions.add(item.get("action").asText());
        }
        assertThat(readerActions)
                .contains("TICKET_CREATED", "TICKET_CLAIMED", "TICKET_REPLIED", "TICKET_RESOLVED", "TICKET_RATED");
        assertThat(readerTimeline.body())
                .doesNotContain(ops.email())
                .contains("工作人员已接单")
                .contains("工作人员回复")
                .contains("处理结论已给出")
                .contains("提交评价");
        // Check the actor fields rather than the raw JSON body: timestamps can legitimately contain
        // any digit sequence (e.g. user id 23 matching ":23:" in a clock time), which made a body
        // substring check order/time dependent.
        String opsId = String.valueOf(ops.userId());
        for (JsonNode item : readerItems) {
            assertThat(item.path("actorName").asText())
                    .doesNotContain(opsId)
                    .doesNotContain(ops.email())
                    .isIn("工作人员", "你", "");
            assertThat(item.path("detail").asText(""))
                    .doesNotContain(ops.email())
                    .doesNotContain(opsId);
        }

        // D6: cursor pagination — page size is honoured, nextCursor walks the rest without gaps
        // or duplicates, and an invalid cursor is rejected.
        HttpResponse<String> firstPage =
                get(port, "/api/me/tickets/" + ticketNo + "/timeline?limit=2", reader.accessToken(), null);
        assertThat(firstPage.statusCode()).isEqualTo(200);
        JsonNode firstPageJson = json(firstPage.body());
        assertThat(firstPageJson.get("items")).hasSize(2);
        assertThat(firstPageJson.get("nextCursor").isNull()).isFalse();
        List<String> walked = new ArrayList<>();
        JsonNode pageNode = firstPageJson;
        while (pageNode != null) {
            for (JsonNode item : pageNode.get("items")) {
                walked.add(item.get("action").asText() + "@" + item.get("at").asText());
            }
            String next = pageNode.get("nextCursor").isNull()
                    ? null
                    : pageNode.get("nextCursor").asText();
            pageNode = next == null
                    ? null
                    : json(get(
                                    port,
                                    "/api/me/tickets/" + ticketNo + "/timeline?limit=2&cursor="
                                            + java.net.URLEncoder.encode(next, java.nio.charset.StandardCharsets.UTF_8),
                                    reader.accessToken(),
                                    null)
                            .body());
        }
        assertThat(walked).hasSize(readerItems.size()).doesNotHaveDuplicates();
        assertThat(get(
                                port,
                                "/api/me/tickets/" + ticketNo + "/timeline?cursor=not-a-cursor",
                                reader.accessToken(),
                                null)
                        .statusCode())
                .isEqualTo(400);
        assertThat(get(port, "/api/me/tickets/" + ticketNo + "/timeline?limit=500", reader.accessToken(), null)
                        .statusCode())
                .isEqualTo(400);

        // Scope guards: only the owner reads the reader timeline; ops endpoints require OPS.
        assertThat(get(port, "/api/me/tickets/" + ticketNo + "/timeline", other.accessToken(), null)
                        .statusCode())
                .isEqualTo(404);
        assertThat(get(port, "/api/ops/tickets/" + ticketNo + "/timeline", reader.accessToken(), null)
                        .statusCode())
                .isEqualTo(403);
        assertThat(get(port, "/api/ops/tickets/btk_missing7/timeline", ops.accessToken(), null)
                        .statusCode())
                .isEqualTo(404);
    }

    @Test
    void kbDeflectionCountsHelpfulVotesWithoutFollowUpTicket() throws Exception {
        Session readerA = register("deflect-a");
        Session readerB = register("deflect-b");
        Session ops = registerOps("deflect-ops");
        String slug = "obs-" + UUID.randomUUID().toString().substring(0, 8);
        long articleId = createKbArticle(
                ops, slug, "观测性知识库条目 " + slug, "关于知识库拦截率统计的说明：读者投了有帮助且窗口内没有新建工单，即视为自助拦截。", slug + ",拦截");

        JsonNode before = metrics(ops);
        int baseSearch = before.get("kbSearchCount").asInt();
        int baseHelpful = before.get("kbHelpfulFeedbackCount").asInt();
        int baseDeflected = before.get("kbDeflectedCount").asInt();

        // A: search -> helpful vote, no follow-up ticket => deflected.
        JsonNode hits = json(get(port, "/api/kb/articles?q=" + slug, readerA.accessToken(), null)
                .body());
        assertThat(hits.size()).isGreaterThanOrEqualTo(1);
        assertThat(postJson(
                                port,
                                "/api/kb/articles/" + articleId + "/feedback",
                                readerA.accessToken(),
                                "{\"helpful\":true}")
                        .statusCode())
                .isEqualTo(200);
        Integer ticketsA = jdbc.queryForObject(
                "SELECT COUNT(*) FROM support_tickets WHERE user_id = ?", Integer.class, readerA.userId());
        assertThat(ticketsA).isZero();

        // B: search -> helpful vote -> opens a ticket inside the window => NOT deflected.
        assertThat(get(port, "/api/kb/articles?q=" + slug, readerB.accessToken(), null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(
                                port,
                                "/api/kb/articles/" + articleId + "/feedback",
                                readerB.accessToken(),
                                "{\"helpful\":true}")
                        .statusCode())
                .isEqualTo(200);
        String ticketNo = createTicket(readerB, "OTHER", "知识库没解决后的工单", "文章投了有帮助但其实没解决，于是建单。");
        assertThat(ticketNo).isNotBlank();

        JsonNode after = metrics(ops);
        assertThat(after.get("kbSearchCount").asInt()).isEqualTo(baseSearch + 2);
        assertThat(after.get("kbHelpfulFeedbackCount").asInt()).isEqualTo(baseHelpful + 2);
        assertThat(after.get("kbDeflectedCount").asInt()).isEqualTo(baseDeflected + 1);
        int deflectedAll = after.get("kbDeflectedCount").asInt();
        int helpfulAll = after.get("kbHelpfulFeedbackCount").asInt();
        double expected = Math.round((double) deflectedAll / helpfulAll * 10_000d) / 10_000d;
        assertThat(after.get("kbDeflectionRate").asDouble()).isCloseTo(expected, within(0.0001));
    }

    // ---------- helpers ----------

    private JsonNode metrics(Session ops) throws Exception {
        HttpResponse<String> response = get(port, "/api/ops/support/metrics", ops.accessToken(), null);
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response.body());
    }

    private JsonNode assistant(Session ops, String ticketNo, String kind) throws Exception {
        HttpResponse<String> response = postJson(
                port, "/api/ops/tickets/" + ticketNo + "/assistant", ops.accessToken(), "{\"kind\":\"" + kind + "\"}");
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response.body());
    }

    private String createTicket(Session reader, String category, String subject, String description) throws Exception {
        HttpResponse<String> response = postJson(
                port,
                "/api/me/tickets",
                reader.accessToken(),
                "{\"category\":\"" + category + "\",\"subject\":\"" + subject + "\",\"description\":\"" + description
                        + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        return json(response.body()).get("ticketNo").asText();
    }

    private long createKbArticle(Session ops, String slug, String title, String body, String tags) throws Exception {
        HttpResponse<String> response = postJson(
                port,
                "/api/ops/kb/articles",
                ops.accessToken(),
                "{\"slug\":\"" + slug + "\",\"title\":\"" + title + "\",\"bodyMd\":\"" + body + "\",\"tags\":\"" + tags
                        + "\"}");
        assertThat(response.statusCode()).isEqualTo(200);
        return json(response.body()).get("id").asLong();
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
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
