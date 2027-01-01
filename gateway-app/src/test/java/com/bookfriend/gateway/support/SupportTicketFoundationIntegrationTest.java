package com.bookfriend.gateway.support;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.payment.channel.VirtualPaySigner;
import com.bookfriend.gateway.support.service.SupportSlaService;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * L0 foundation of the ticket system: SLA clocks + breach scan/alert, reader attachments
 * (owner/ops scoped, magic-byte checked, nosniff download), and the rule that a REFUNDED
 * resolution must be backed by a real refund whose idempotency key is bound to the ticket.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportTicketFoundationIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String MERCHANT_PUBLIC_KEY =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEArpu/XVW69Y2IrckQR/KqryMO8T0mvGl3dzGaqbIYyvD7BjE6w1RQtgYpoCFW6sJrK0j/j4g1N2pylXbels410OigXS7v9PTtDrv4verRACMIqDmkQtltYPV2TJUTGsgko/if/2Ink6sKPQ8KNjmcopNvsRiLSR148GXMigpCATz6Gt6XDmCXwERo2D05Ax8LgsHy38etwPtPgEkJsQabilMgyGzWv4WFm4Y8CwsCoARsyA6NwNk2Md1GlUbAUOCXIwYxHW3jA0MidtXleHkpTCHjWaNSP2cindDHRZvjMUFoLV6cr+0FjLFM6KZLINCbmN71tQ7zzJ5O9g7wXNxLzwIDAQAB";
    private static final long PACK_PRICE_FEN = 1000L;
    private static final long PACK_INCLUDED_MICROS = 2_000_000L;
    private static final byte[] PNG_BYTES = {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private static final StubVirtualPay STUB = createStub();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CreditPackMapper creditPackMapper;

    @Autowired
    SupportSlaService slaService;

    @Value("${bf.gateway.payment.test-only.platform-private-key}")
    String platformPrivateKeyBase64;

    private PrivateKey platformPrivateKey;
    private final List<Long> createdUsers = new ArrayList<>();
    private final List<String> createdTickets = new ArrayList<>();
    private final List<String> createdOrders = new ArrayList<>();
    private final List<String> createdPacks = new ArrayList<>();

    private static StubVirtualPay createStub() {
        try {
            return new StubVirtualPay(VirtualPaySigner.parsePublicKey(MERCHANT_PUBLIC_KEY));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void paymentProperties(DynamicPropertyRegistry registry) {
        registry.add("bf.gateway.payment.virtualpay.base-url", STUB::baseUrl);
    }

    @AfterAll
    static void closeStub() {
        STUB.close();
    }

    @BeforeEach
    void setUp() {
        platformPrivateKey = VirtualPaySigner.parsePrivateKey(platformPrivateKeyBase64);
        STUB.reset();
    }

    @AfterEach
    void cleanUp() {
        for (String ticketNo : createdTickets) {
            jdbc.update(
                    "DELETE FROM outbound_messages WHERE template = 'SUPPORT_SLA_BREACH' AND body LIKE ?",
                    "%" + ticketNo + "%");
        }
        for (String orderNo : createdOrders) {
            jdbc.update("DELETE FROM refund_orders WHERE order_no = ?", orderNo);
            jdbc.update("DELETE FROM payment_orders WHERE order_no = ?", orderNo);
        }
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
        for (String code : createdPacks) {
            jdbc.update("DELETE FROM credit_packs WHERE code = ?", code);
        }
    }

    // ---------- SLA ----------

    @Test
    void slaClocksAreStampedOnCreateBreachedOnceByScanAndClearedByFirstReply() throws Exception {
        Session reader = register("sla-reader");
        Session ops = registerOps("sla-ops");
        String ticketNo = createTicket(reader, "USAGE", "回复很慢的咨询", "想咨询一下用量统计口径。", null, null);

        JsonNode created = json(get(port, "/api/me/tickets/" + ticketNo, reader.accessToken(), null)
                .body());
        Instant firstDue = Instant.parse(created.get("firstResponseDueAt").asText());
        Instant resolveDue = Instant.parse(created.get("resolveDueAt").asText());
        assertThat(Duration.between(firstDue, resolveDue).toMinutes()).isEqualTo(1200L);
        assertThat(created.get("firstRespondedAt").isNull()).isTrue();
        assertThat(created.get("firstResponseBreachedAt").isNull()).isTrue();
        assertThat(created.get("resolveBreachedAt").isNull()).isTrue();

        // Move both deadlines into the past: the scan stamps both breaches and alerts once each.
        jdbc.update(
                "UPDATE support_tickets SET first_response_due_at = ?, resolve_due_at = ? WHERE ticket_no = ?",
                Timestamp.from(Instant.now().minusSeconds(600)),
                Timestamp.from(Instant.now().minusSeconds(300)),
                ticketNo);
        SupportSlaService.ScanResult firstScan = slaService.scan();
        assertThat(firstScan.firstResponse()).isGreaterThanOrEqualTo(1);
        assertThat(firstScan.resolve()).isGreaterThanOrEqualTo(1);

        List<java.util.Map<String, Object>> alerts = jdbc.queryForList(
                "SELECT recipient, subject, body FROM outbound_messages "
                        + "WHERE template = 'SUPPORT_SLA_BREACH' AND body LIKE ? ORDER BY id",
                "%" + ticketNo + "%");
        assertThat(alerts).hasSize(2);
        assertThat(alerts.get(0).get("recipient")).isEqualTo("ops@bookfriend.local");
        assertThat(String.valueOf(alerts.get(0).get("subject")))
                .contains("[FIRST_RESPONSE]")
                .contains(ticketNo);
        assertThat(String.valueOf(alerts.get(1).get("subject")))
                .contains("[RESOLVE]")
                .contains(ticketNo);

        SupportSlaService.ScanResult secondScan = slaService.scan();
        assertThat(secondScan.firstResponse()).isZero();
        assertThat(secondScan.resolve()).isZero();
        Integer alertCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbound_messages WHERE template = 'SUPPORT_SLA_BREACH' AND body LIKE ?",
                Integer.class,
                "%" + ticketNo + "%");
        assertThat(alertCount).isEqualTo(2);

        // First ops reply stamps firstRespondedAt and is visible to the reader.
        HttpResponse<String> replied = postJson(
                port, "/api/ops/tickets/" + ticketNo + "/messages", ops.accessToken(), "{\"body\":\"用量按上游返回计费。\"}");
        assertThat(replied.statusCode()).isEqualTo(200);
        assertThat(json(replied.body()).get("firstRespondedAt").isNull()).isFalse();
        JsonNode readerView = json(get(port, "/api/me/tickets/" + ticketNo, reader.accessToken(), null)
                .body());
        assertThat(readerView.get("firstRespondedAt").isNull()).isFalse();
        assertThat(readerView.get("firstResponseBreachedAt").isNull()).isFalse();
    }

    @Test
    void slaScanLeavesTicketsWithinDeadlineAlone() throws Exception {
        Session reader = register("sla-fresh");
        String ticketNo = createTicket(reader, "OTHER", "刚创建的正常工单", "这条工单刚创建，不应被标记超时。", null, null);
        slaService.scan();
        JsonNode view = json(get(port, "/api/me/tickets/" + ticketNo, reader.accessToken(), null)
                .body());
        assertThat(view.get("firstResponseBreachedAt").isNull()).isTrue();
        assertThat(view.get("resolveBreachedAt").isNull()).isTrue();
        Integer alerts = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbound_messages WHERE template = 'SUPPORT_SLA_BREACH' AND body LIKE ?",
                Integer.class,
                "%" + ticketNo + "%");
        assertThat(alerts).isZero();
    }

    // ---------- attachments ----------

    @Test
    void attachmentsAreValidatedOwnerScopedCountedAndServedWithNosniff() throws Exception {
        Session reader = register("att-reader");
        Session other = register("att-other");
        Session ops = registerOps("att-ops");
        String ticketNo = createTicket(reader, "BILLING", "扣费截图说明", "附上扣费页面截图与文字说明，请核对。", null, null);

        HttpResponse<String> uploaded = upload(reader.accessToken(), ticketNo, "扣费截图.png", "image/png", PNG_BYTES);
        assertThat(uploaded.statusCode()).isEqualTo(201);
        JsonNode meta = json(uploaded.body());
        long attachmentId = meta.get("id").asLong();
        assertThat(meta.get("fileName").asText()).isEqualTo("扣费截图.png");
        assertThat(meta.get("contentType").asText()).isEqualTo("image/png");
        assertThat(meta.get("sizeBytes").asInt()).isEqualTo(PNG_BYTES.length);
        assertThat(meta.get("uploaderRole").asText()).isEqualTo("READER");
        createdTickets.add(ticketNo);

        // Detail carries metadata (never bytes); owner downloads with nosniff + attachment disposition.
        JsonNode detail = json(get(port, "/api/me/tickets/" + ticketNo, reader.accessToken(), null)
                .body());
        assertThat(detail.get("attachments")).hasSize(1);
        assertThat(detail.get("attachments").get(0).get("fileName").asText()).isEqualTo("扣费截图.png");
        assertThat(detail.get("attachments").get(0).has("content")).isFalse();
        HttpResponse<byte[]> downloaded =
                download(port, "/api/me/tickets/" + ticketNo + "/attachments/" + attachmentId, reader.accessToken());
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(downloaded.body()).isEqualTo(PNG_BYTES);
        assertThat(downloaded.headers().firstValue("Content-Type").orElse("")).isEqualTo("image/png");
        assertThat(downloaded.headers().firstValue("X-Content-Type-Options").orElse(""))
                .isEqualTo("nosniff");
        assertThat(downloaded.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment");

        // Ops can download; another reader can neither see the ticket, upload, nor download.
        HttpResponse<byte[]> opsDownload =
                download(port, "/api/ops/tickets/" + ticketNo + "/attachments/" + attachmentId, ops.accessToken());
        assertThat(opsDownload.statusCode()).isEqualTo(200);
        assertThat(opsDownload.body()).isEqualTo(PNG_BYTES);
        assertThat(upload(other.accessToken(), ticketNo, "x.png", "image/png", PNG_BYTES)
                        .statusCode())
                .isEqualTo(404);
        assertThat(download(port, "/api/me/tickets/" + ticketNo + "/attachments/" + attachmentId, other.accessToken())
                        .statusCode())
                .isEqualTo(404);
        assertThat(get(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/attachments/" + attachmentId,
                                reader.accessToken(),
                                null)
                        .statusCode())
                .isEqualTo(403);
        assertThat(upload(null, ticketNo, "x.png", "image/png", PNG_BYTES).statusCode())
                .isEqualTo(401);

        // Magic bytes must match the declared type; unsupported types and oversized files are refused.
        HttpResponse<String> spoofed = upload(reader.accessToken(), ticketNo, "fake.pdf", "application/pdf", PNG_BYTES);
        assertThat(spoofed.statusCode()).isEqualTo(400);
        assertThat(json(spoofed.body()).get("error").get("message").asText()).contains("文件类型不符");
        assertThat(upload(
                                reader.accessToken(),
                                ticketNo,
                                "page.html",
                                "text/html",
                                "<b>x</b>".getBytes(StandardCharsets.UTF_8))
                        .statusCode())
                .isEqualTo(400);
        byte[] tooBig = new byte[2 * 1024 * 1024 + 1];
        java.util.Arrays.fill(tooBig, (byte) 'a');
        HttpResponse<String> oversized = upload(reader.accessToken(), ticketNo, "big.txt", "text/plain", tooBig);
        assertThat(oversized.statusCode()).isEqualTo(400);
        assertThat(json(oversized.body()).get("error").get("message").asText()).contains("大小上限");

        // Plain text is accepted and the per-ticket cap (5) rejects the sixth file.
        assertThat(upload(
                                reader.accessToken(),
                                ticketNo,
                                "note.txt",
                                "text/plain",
                                "账本截图见附件".getBytes(StandardCharsets.UTF_8))
                        .statusCode())
                .isEqualTo(201);
        for (int index = 0; index < 3; index++) {
            assertThat(upload(
                                    reader.accessToken(),
                                    ticketNo,
                                    "note-" + index + ".txt",
                                    "text/plain",
                                    ("补充" + index).getBytes(StandardCharsets.UTF_8))
                            .statusCode())
                    .isEqualTo(201);
        }
        HttpResponse<String> overflow = upload(
                reader.accessToken(), ticketNo, "note-6.txt", "text/plain", "第六个".getBytes(StandardCharsets.UTF_8));
        assertThat(overflow.statusCode()).isEqualTo(409);
        assertThat(json(overflow.body()).get("error").get("message").asText()).contains("最多 5 个附件");

        // A closed ticket accepts no more evidence.
        assertThat(postJson(
                                port,
                                "/api/ops/tickets/" + ticketNo + "/resolve",
                                ops.accessToken(),
                                "{\"resolution\":\"EXPLAINED\",\"note\":\"已核对账本，扣费与用量一致。\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(port, "/api/ops/tickets/" + ticketNo + "/close", ops.accessToken(), "{}")
                        .statusCode())
                .isEqualTo(200);
        HttpResponse<String> onClosed = upload(
                reader.accessToken(), ticketNo, "late.txt", "text/plain", "结案后补充".getBytes(StandardCharsets.UTF_8));
        assertThat(onClosed.statusCode()).isEqualTo(409);
        assertThat(json(onClosed.body()).get("error").get("message").asText()).contains("已结案");
    }

    // ---------- ticket-linked refund ----------

    @Test
    void refundedResolutionNeedsRealRefundAndTicketRefundIsIdempotentAudited() throws Exception {
        Session reader = register("refund-reader");
        Session ops = registerOps("refund-ops");
        Session secondOps = registerOps("refund-ops2");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createPaidOrder(reader, packCode);

        String withOrder = createTicket(reader, "BILLING", "申请退款", "额度包未使用，希望全额退款。", null, orderNo);
        String withoutOrder = createTicket(reader, "BILLING", "没有订单号的咨询", "这笔扣费我不太理解，请解释。", null, null);

        // REFUNDED without a real refund is refused: the conclusion cannot outrun the ledger.
        HttpResponse<String> unbacked = postJson(
                port,
                "/api/ops/tickets/" + withOrder + "/resolve",
                ops.accessToken(),
                "{\"resolution\":\"REFUNDED\",\"note\":\"已答应退款但尚未操作。\"}");
        assertThat(unbacked.statusCode()).isEqualTo(409);
        assertThat(json(unbacked.body()).get("error").get("message").asText()).contains("发起退款");

        // Reason is validated; a ticket without an order cannot trigger an order refund.
        assertThat(postJson(port, "/api/ops/tickets/" + withOrder + "/refund", ops.accessToken(), "{\"reason\":\"短\"}")
                        .statusCode())
                .isEqualTo(400);
        HttpResponse<String> noOrder = postJson(
                port, "/api/ops/tickets/" + withoutOrder + "/refund", ops.accessToken(), "{\"reason\":\"读者申请退款\"}");
        assertThat(noOrder.statusCode()).isEqualTo(409);
        assertThat(json(noOrder.body()).get("error").get("message").asText()).contains("未关联订单号");

        // Refund from the ticket: full refund of the unused pack, refundNo recorded on the ticket.
        HttpResponse<String> refunded = postJson(
                port, "/api/ops/tickets/" + withOrder + "/refund", ops.accessToken(), "{\"reason\":\"额度未使用，全额退款\"}");
        assertThat(refunded.statusCode()).isEqualTo(200);
        JsonNode refundedView = json(refunded.body());
        String refundNo = refundedView.get("refundNo").asText();
        assertThat(refundNo).startsWith("brf_");
        assertThat(jdbc.queryForObject("SELECT status FROM refund_orders WHERE refund_no = ?", String.class, refundNo))
                .isEqualTo("APPLYING");

        // SUP-7: an APPLYING (not yet confirmed) refund is NOT money refunded: the REFUNDED
        // conclusion must still be refused until the refund order reaches SUCCESS.
        HttpResponse<String> resolveWhileApplying = postJson(
                port,
                "/api/ops/tickets/" + withOrder + "/resolve",
                ops.accessToken(),
                "{\"resolution\":\"REFUNDED\",\"note\":\"退款还在途中，提前给出已退款结论。\"}");
        assertThat(resolveWhileApplying.statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAID");
        Integer refundRows =
                jdbc.queryForObject("SELECT COUNT(*) FROM refund_orders WHERE order_no = ?", Integer.class, orderNo);
        assertThat(refundRows).isEqualTo(1);

        // Replays from the same or another operator return the same refundNo without a second refund.
        HttpResponse<String> replay = postJson(
                port, "/api/ops/tickets/" + withOrder + "/refund", ops.accessToken(), "{\"reason\":\"额度未使用，全额退款\"}");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json(replay.body()).get("refundNo").asText()).isEqualTo(refundNo);
        HttpResponse<String> otherOperator = postJson(
                port,
                "/api/ops/tickets/" + withOrder + "/refund",
                secondOps.accessToken(),
                "{\"reason\":\"换一位运营重试退款\"}");
        assertThat(otherOperator.statusCode()).isEqualTo(200);
        assertThat(json(otherOperator.body()).get("refundNo").asText()).isEqualTo(refundNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_orders WHERE order_no = ?", Integer.class, orderNo))
                .isEqualTo(1);

        // The channel confirms asynchronously; the linked order then flips to REFUNDED.
        STUB.completeRefund(refundNo);
        HttpResponse<String> refundCallback =
                STUB.fireRefundSuccessCallback(port, orderNo, refundNo, platformPrivateKey);
        assertThat(refundCallback.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("REFUNDED");

        // Now the REFUNDED conclusion is accepted, and the reader is notified.
        HttpResponse<String> resolved = postJson(
                port,
                "/api/ops/tickets/" + withOrder + "/resolve",
                ops.accessToken(),
                "{\"resolution\":\"REFUNDED\",\"note\":\"额度包已全额退款，退款单 " + refundNo + "。\"}");
        assertThat(resolved.statusCode()).isEqualTo(200);
        assertThat(json(resolved.body()).get("resolution").asText()).isEqualTo("REFUNDED");
        assertThat(json(resolved.body()).get("refundNo").asText()).isEqualTo(refundNo);

        // Both the ticket action and the underlying refund action are in the audit log.
        List<String> ticketActions = jdbc.queryForList(
                "SELECT action FROM audit_logs WHERE target_type = 'TICKET' AND target_id = ? ORDER BY id",
                String.class,
                withOrder);
        assertThat(ticketActions).contains("TICKET_REFUND", "TICKET_RESOLVED");
        Integer refundAudits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action = 'REFUND_APPLY_OPS' AND target_id = ?",
                Integer.class,
                orderNo);
        assertThat(refundAudits).isGreaterThanOrEqualTo(1);
    }

    @Test
    void failedRefundDoesNotLockTheTicketAndAllowsARetry() throws Exception {
        Session reader = register("refund-retry-reader");
        Session ops = registerOps("refund-retry-ops");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createPaidOrder(reader, packCode);
        String ticketNo = createTicket(reader, "BILLING", "退款失败后重试", "退款未成功，请再试一次。", null, orderNo);

        HttpResponse<String> first = postJson(
                port, "/api/ops/tickets/" + ticketNo + "/refund", ops.accessToken(), "{\"reason\":\"第一次退款尝试\"}");
        assertThat(first.statusCode()).isEqualTo(200);
        String firstRefundNo = json(first.body()).get("refundNo").asText();

        // Simulate the channel reporting a terminal failure for the first refund.
        STUB.failRefund(firstRefundNo);
        jdbc.update(
                "UPDATE refund_orders SET status = 'FAILED', fail_reason = 'CHANNEL_REFUND_FAILED' WHERE refund_no = ?",
                firstRefundNo);

        // SUP-NEW-1: a FAILED refund must not permanently lock the ticket nor replay the failed result.
        HttpResponse<String> retry = postJson(
                port, "/api/ops/tickets/" + ticketNo + "/refund", ops.accessToken(), "{\"reason\":\"渠道失败后重试退款\"}");
        assertThat(retry.statusCode()).isEqualTo(200);
        String secondRefundNo = json(retry.body()).get("refundNo").asText();
        assertThat(secondRefundNo).isNotEqualTo(firstRefundNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_orders WHERE order_no = ?", Integer.class, orderNo))
                .isEqualTo(2);

        // Still not refunded (APPLYING) -> REFUNDED conclusion stays refused.
        HttpResponse<String> resolve = postJson(
                port,
                "/api/ops/tickets/" + ticketNo + "/resolve",
                ops.accessToken(),
                "{\"resolution\":\"REFUNDED\",\"note\":\"第二次退款尚未确认。\"}");
        assertThat(resolve.statusCode()).isEqualTo(409);
    }

    // ---------- helpers ----------

    private String createPack(long priceCents, long includedMicros) {
        String code = "tpack-" + UUID.randomUUID().toString().substring(0, 10);
        createdPacks.add(code);
        CreditPackRow pack = new CreditPackRow();
        pack.setCode(code);
        pack.setName("测试额度包");
        pack.setPriceCents(priceCents);
        pack.setIncludedMicros(includedMicros);
        pack.setStatus("ACTIVE");
        pack.setCreatedAt(Instant.now());
        creditPackMapper.insert(pack);
        return code;
    }

    private String createPaidOrder(Session session, String productCode) throws Exception {
        HttpResponse<String> created = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + productCode + "\"}",
                java.util.Map.of(
                        "Idempotency-Key", "k-" + UUID.randomUUID().toString().substring(0, 12)));
        assertThat(created.statusCode()).isEqualTo(201);
        String orderNo = json(created.body()).get("orderNo").asText();
        createdOrders.add(orderNo);
        STUB.markPaid(orderNo);
        HttpResponse<String> callback = STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAID");
        return orderNo;
    }

    private String createTicket(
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
        String ticketNo = json(response.body()).get("ticketNo").asText();
        createdTickets.add(ticketNo);
        return ticketNo;
    }

    private HttpResponse<String> upload(
            String token, String ticketNo, String fileName, String contentType, byte[] content) throws Exception {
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
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/me/tickets/" + ticketNo + "/attachments"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
