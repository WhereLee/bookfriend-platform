package com.bookfriend.gateway.support;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.support.service.SupportSlaService;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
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
 * KB self-service (scoring + feedback), reader satisfaction and auto-close, and the ops-side
 * attachment upload / EICAR scan path added in the L1/D round.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportKbLifecycleIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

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
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
    }

    // ---------- KB ----------

    @Test
    void kbArticlesScoreDeterministicallyAndFeedbackCounts() throws Exception {
        Session ops = registerOps("kb-ops");
        Session reader = register("kb-reader");

        HttpResponse<String> created = postJson(
                port,
                "/api/ops/kb/articles",
                ops.accessToken(),
                "{\"slug\":\"dup-charge\",\"title\":\"为什么会出现重复扣费\",\"bodyMd\":\"一次回答只会结算一次，预冻结金额不是实扣金额，结算后会释放多余冻结。\",\"tags\":\"扣费,退款\"}");
        assertThat(created.statusCode()).isEqualTo(200);
        JsonNode article = json(created.body());
        assertThat(article.get("status").asText()).isEqualTo("PUBLISHED");
        long articleId = article.get("id").asLong();
        assertThat(postJson(
                                port,
                                "/api/ops/kb/articles",
                                ops.accessToken(),
                                "{\"slug\":\"cancel-renew\",\"title\":\"如何取消自动续费\",\"bodyMd\":\"在云端服务面板关闭自动续费，本地立即停扣，渠道解约由系统自动补偿。\",\"tags\":\"续费,取消\"}")
                        .statusCode())
                .isEqualTo(200);
        HttpResponse<String> draft = postJson(
                port,
                "/api/ops/kb/articles",
                ops.accessToken(),
                "{\"slug\":\"draft-one\",\"title\":\"草稿文章不应被检索到\",\"bodyMd\":\"这是一篇尚未发布的草稿文章内容。\",\"tags\":\"扣费\",\"status\":\"DRAFT\"}");
        assertThat(draft.statusCode()).isEqualTo(200);
        long draftId = json(draft.body()).get("id").asLong();

        // Authoring guards.
        assertThat(postJson(
                                port,
                                "/api/ops/kb/articles",
                                ops.accessToken(),
                                "{\"slug\":\"dup-charge\",\"title\":\"重复的 slug 文章\",\"bodyMd\":\"正文长度足够长但没有意义。\"}")
                        .statusCode())
                .isEqualTo(409);
        assertThat(postJson(
                                port,
                                "/api/ops/kb/articles",
                                ops.accessToken(),
                                "{\"slug\":\"BAD SLUG\",\"title\":\"非法 slug 文章\",\"bodyMd\":\"正文长度足够长但没有意义。\"}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/kb/articles",
                                ops.accessToken(),
                                "{\"title\":\"短\",\"bodyMd\":\"正文长度足够长但没有意义。\"}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/kb/articles",
                                reader.accessToken(),
                                "{\"title\":\"读者不能写文章\",\"bodyMd\":\"正文长度足够长但没有意义。\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(get(port, "/api/ops/kb/articles", reader.accessToken(), null).statusCode())
                .isEqualTo(403);
        assertThat(get(port, "/api/ops/kb/articles", ops.accessToken(), null).body())
                .contains("draft-one");

        // Deterministic scoring: title hit (5) beats tag hit (3) beats body hit (1); drafts hidden.
        JsonNode hits = json(
                get(port, "/api/kb/articles?q=重复扣费", reader.accessToken(), null).body());
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).get("slug").asText()).isEqualTo("dup-charge");
        assertThat(hits.get(0).get("score").asInt()).isGreaterThanOrEqualTo(5);
        JsonNode renew = json(
                get(port, "/api/kb/articles?q=取消续费", reader.accessToken(), null).body());
        assertThat(renew.get(0).get("slug").asText()).isEqualTo("cancel-renew");
        JsonNode empty = json(
                get(port, "/api/kb/articles?q=", reader.accessToken(), null).body());
        assertThat(empty).isEmpty();
        JsonNode none = json(get(port, "/api/kb/articles?q=完全不存在的问题词", reader.accessToken(), null)
                .body());
        assertThat(none).isEmpty();
        assertThat(get(port, "/api/kb/articles?q=扣费", reader.accessToken(), null)
                        .body())
                .doesNotContain("draft-one");
        assertThat(get(port, "/api/kb/articles?q=扣费", null, null).statusCode()).isEqualTo(401);

        // Feedback increments the chosen counter; drafts are not votable; counts reach metrics.
        assertThat(postJson(
                                port,
                                "/api/kb/articles/" + draftId + "/feedback",
                                reader.accessToken(),
                                "{\"helpful\":true}")
                        .statusCode())
                .isEqualTo(404);
        HttpResponse<String> helpful = postJson(
                port, "/api/kb/articles/" + articleId + "/feedback", reader.accessToken(), "{\"helpful\":true}");
        assertThat(helpful.statusCode()).isEqualTo(200);
        assertThat(json(helpful.body()).get("helpfulCount").asInt()).isEqualTo(1);
        assertThat(json(helpful.body()).get("unhelpfulCount").asInt()).isEqualTo(0);
        // SUP-19/AUTH-11: repeating the same vote is idempotent and never inflates the counters.
        HttpResponse<String> helpfulAgain = postJson(
                port, "/api/kb/articles/" + articleId + "/feedback", reader.accessToken(), "{\"helpful\":true}");
        assertThat(json(helpfulAgain.body()).get("helpfulCount").asInt()).isEqualTo(1);
        assertThat(json(helpfulAgain.body()).get("unhelpfulCount").asInt()).isEqualTo(0);
        // Switching the vote moves the counters by one instead of crediting both kinds.
        HttpResponse<String> unhelpful = postJson(
                port, "/api/kb/articles/" + articleId + "/feedback", reader.accessToken(), "{\"helpful\":false}");
        assertThat(json(unhelpful.body()).get("helpfulCount").asInt()).isEqualTo(0);
        assertThat(json(unhelpful.body()).get("unhelpfulCount").asInt()).isEqualTo(1);
        HttpResponse<String> unhelpfulAgain = postJson(
                port, "/api/kb/articles/" + articleId + "/feedback", reader.accessToken(), "{\"helpful\":false}");
        assertThat(json(unhelpfulAgain.body()).get("helpfulCount").asInt()).isEqualTo(0);
        assertThat(json(unhelpfulAgain.body()).get("unhelpfulCount").asInt()).isEqualTo(1);
        assertThat(postJson(port, "/api/kb/articles/" + articleId + "/feedback", reader.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(400);
        JsonNode metrics = json(
                get(port, "/api/ops/support/metrics", ops.accessToken(), null).body());
        // SUP-22: ops metrics now read the same detail-row ledger as deflection (distinct
        // user+article per kind within the lookback window), so the earlier helpful vote still
        // counts here even though the per-article counter reflects the reader's current vote.
        assertThat(metrics.get("kbHelpfulCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.get("kbUnhelpfulCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.get("kbHelpfulFeedbackCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.get("kbHelpfulRate").isNull()).isFalse();
    }

    // ---------- satisfaction + auto close ----------

    @Test
    void readerRatesOnlyResolvedTicketOnceAndAutoCloseClosesStaleResolvedTicket() throws Exception {
        Session reader = register("rate-reader");
        Session other = register("rate-other");
        Session ops = registerOps("rate-ops");
        String ticketNo = createTicket(reader, "OTHER", "评价用例工单", "解决之后我会给一个评价。");

        HttpResponse<String> early = postJson(
                port, "/api/me/tickets/" + ticketNo + "/satisfaction", reader.accessToken(), "{\"satisfied\":true}");
        assertThat(early.statusCode()).isEqualTo(409);
        assertThat(json(early.body()).get("error").get("message").asText()).contains("解决后");

        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"已说明处理结果，无需退款。\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(
                                port,
                                "/api/me/tickets/" + ticketNo + "/satisfaction",
                                other.accessToken(),
                                "{\"satisfied\":true}")
                        .statusCode())
                .isEqualTo(404);
        assertThat(postJson(
                                port,
                                "/api/me/tickets/" + ticketNo + "/satisfaction",
                                reader.accessToken(),
                                "{\"note\":\"缺字段\"}")
                        .statusCode())
                .isEqualTo(400);
        HttpResponse<String> rated = postJson(
                port,
                "/api/me/tickets/" + ticketNo + "/satisfaction",
                reader.accessToken(),
                "{\"satisfied\":true,\"note\":\"解释清楚\"}");
        assertThat(rated.statusCode()).isEqualTo(200);
        JsonNode ratedView = json(rated.body());
        assertThat(ratedView.get("satisfaction").asInt()).isEqualTo(1);
        assertThat(ratedView.get("satisfactionNote").asText()).isEqualTo("解释清楚");
        assertThat(ratedView.get("ratedAt").isNull()).isFalse();
        HttpResponse<String> again = postJson(
                port, "/api/me/tickets/" + ticketNo + "/satisfaction", reader.accessToken(), "{\"satisfied\":false}");
        assertThat(again.statusCode()).isEqualTo(409);

        // SUP-10: 24h before auto-close the reader receives a TICKET_CLOSE_SOON notice once.
        jdbc.update(
                "UPDATE support_tickets SET resolved_at = ? WHERE ticket_no = ?",
                Timestamp.from(Instant.now().minusSeconds(6 * 86400L + 12 * 3600L)),
                ticketNo);
        assertThat(slaService.remindCloseSoon()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'TICKET_CLOSE_SOON'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(1);
        slaService.remindCloseSoon();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'TICKET_CLOSE_SOON'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(1);
        // Auto-close only touches RESOLVED tickets older than the configured window.
        jdbc.update(
                "UPDATE support_tickets SET resolved_at = ? WHERE ticket_no = ?",
                Timestamp.from(Instant.now().minusSeconds(8 * 86400L)),
                ticketNo);
        int closed = slaService.autoCloseResolved();
        assertThat(closed).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM support_tickets WHERE ticket_no = ?", String.class, ticketNo))
                .isEqualTo("CLOSED");
        JsonNode metrics = json(
                get(port, "/api/ops/support/metrics", ops.accessToken(), null).body());
        assertThat(metrics.get("ratedCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.get("satisfactionRate").isNull()).isFalse();

        // SUP-10: a reply more than 24h after closure is rejected; inside the window it reopens.
        jdbc.update(
                "UPDATE support_tickets SET closed_at = ? WHERE ticket_no = ?",
                Timestamp.from(Instant.now().minusSeconds(25 * 3600L)),
                ticketNo);
        assertThat(postJson(
                                port,
                                "/api/me/tickets/" + ticketNo + "/messages",
                                reader.accessToken(),
                                "{\"body\":\"结案后还想追问\"}")
                        .statusCode())
                .isEqualTo(409);
        jdbc.update(
                "UPDATE support_tickets SET closed_at = ? WHERE ticket_no = ?",
                Timestamp.from(Instant.now().minusSeconds(3600L)),
                ticketNo);
        assertThat(postJson(
                                port,
                                "/api/me/tickets/" + ticketNo + "/messages",
                                reader.accessToken(),
                                "{\"body\":\"结案 1 小时内补充说明\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM support_tickets WHERE ticket_no = ?", String.class, ticketNo))
                .isNotEqualTo("CLOSED");
        assertThat(jdbc.queryForObject(
                        "SELECT reopen_count FROM support_tickets WHERE ticket_no = ?", Integer.class, ticketNo))
                .isGreaterThanOrEqualTo(1);
    }

    // ---------- attachments: ops upload + EICAR ----------

    @Test
    void opsCanUploadEvidenceAndEicarSignatureIsRejected() throws Exception {
        Session reader = register("att2-reader");
        Session ops = registerOps("att2-ops");
        Session otherOps = registerOps("att2-ops2");
        String ticketNo = createTicket(reader, "BILLING", "附件补充用例", "运营会上传一份账本导出作为证据。");

        HttpResponse<String> opsUpload = upload(
                ops.accessToken(),
                "/api/ops/tickets/" + ticketNo + "/attachments",
                "ledger.txt",
                "text/plain",
                "账本导出：2026-12-31 无重复结算。".getBytes(StandardCharsets.UTF_8));
        assertThat(opsUpload.statusCode()).isEqualTo(201);
        JsonNode meta = json(opsUpload.body());
        assertThat(meta.get("uploaderRole").asText()).isEqualTo("OPS");
        assertThat(meta.get("fileName").asText()).isEqualTo("ledger.txt");

        JsonNode detail = json(get(port, "/api/me/tickets/" + ticketNo, reader.accessToken(), null)
                .body());
        assertThat(detail.get("attachments")).hasSize(1);
        assertThat(detail.get("attachments").get(0).get("uploaderRole").asText())
                .isEqualTo("OPS");
        HttpResponse<byte[]> downloaded = download(
                port,
                "/api/me/tickets/" + ticketNo + "/attachments/" + meta.get("id").asLong(),
                reader.accessToken());
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(new String(downloaded.body(), StandardCharsets.UTF_8)).contains("无重复结算");

        // EICAR test signature is rejected on both channels; readers cannot call the ops upload route.
        String eicar = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
        HttpResponse<String> rejected = upload(
                ops.accessToken(),
                "/api/ops/tickets/" + ticketNo + "/attachments",
                "note.txt",
                "text/plain",
                eicar.getBytes(StandardCharsets.UTF_8));
        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(json(rejected.body()).get("error").get("message").asText()).contains("安全扫描");
        assertThat(upload(
                                reader.accessToken(),
                                "/api/me/tickets/" + ticketNo + "/attachments",
                                "note.txt",
                                "text/plain",
                                eicar.getBytes(StandardCharsets.UTF_8))
                        .statusCode())
                .isEqualTo(400);
        assertThat(upload(
                                reader.accessToken(),
                                "/api/ops/tickets/" + ticketNo + "/attachments",
                                "note.txt",
                                "text/plain",
                                "读者越权上传".getBytes(StandardCharsets.UTF_8))
                        .statusCode())
                .isEqualTo(403);
        assertThat(upload(
                                otherOps.accessToken(),
                                "/api/ops/tickets/" + ticketNo + "/attachments",
                                "ok.txt",
                                "text/plain",
                                "另一位运营也可以补充证据".getBytes(StandardCharsets.UTF_8))
                        .statusCode())
                .isEqualTo(201);
    }

    // ---------- helpers ----------

    private String createTicket(Session reader, String category, String subject, String description) throws Exception {
        HttpResponse<String> response = postJson(
                port,
                "/api/me/tickets",
                reader.accessToken(),
                "{\"category\":\"" + category + "\",\"subject\":\"" + subject + "\",\"description\":\"" + description
                        + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        String ticketNo = json(response.body()).get("ticketNo").asText();
        createdTickets.add(ticketNo);
        return ticketNo;
    }

    private HttpResponse<String> upload(String token, String path, String fileName, String contentType, byte[] content)
            throws Exception {
        String boundary = "----bfBoundary" + UUID.randomUUID().toString().replace("-", "");
        byte[] head = ("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                        + "Content-Type: " + contentType + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(head);
        out.write(content);
        out.write(tail);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<byte[]> download(int port, String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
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
