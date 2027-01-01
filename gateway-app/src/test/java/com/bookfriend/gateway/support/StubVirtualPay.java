package com.bookfriend.gateway.support;

import com.bookfriend.gateway.payment.channel.VirtualPaySigner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * Loopback VirtualPay stub implementing the signed merchant protocol: it verifies merchant
 * signatures, keeps trade/refund state, answers query/close/refund/bill calls and can deliver
 * signed callbacks to the gateway webhook. Only replaces the external channel boundary.
 */
public final class StubVirtualPay implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private final HttpServer server;
    private final PublicKey merchantPublicKey;
    private final Map<String, StubTrade> trades = new ConcurrentHashMap<>();
    private final Map<String, StubRefund> refunds = new ConcurrentHashMap<>();
    private final Map<String, String> agreements = new ConcurrentHashMap<>();
    private final List<CapturedRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> hiddenFromBill = ConcurrentHashMap.newKeySet();
    private final List<Map<String, Object>> extraBillTrades = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> extraBillRefunds = Collections.synchronizedList(new ArrayList<>());
    private volatile int failNextPrepayTimes;
    private volatile int failNextDebitTimes;
    private volatile int failNextCancelAgreementTimes;
    private volatile boolean closeRefusesWithAlreadyPaid;
    private volatile boolean refundFailsNext;

    public StubVirtualPay(PublicKey merchantPublicKey) throws IOException {
        this.merchantPublicKey = merchantPublicKey;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/vp/v1/", this::handle);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<CapturedRequest> requests() {
        return requests;
    }

    public List<CapturedRequest> requestsTo(String path) {
        synchronized (requests) {
            return requests.stream().filter(r -> r.path().equals(path)).toList();
        }
    }

    public void failNextPrepay(int times) {
        this.failNextPrepayTimes = times;
    }

    public void failNextDebit(int times) {
        this.failNextDebitTimes = times;
    }

    /** Makes the next {@code times} agreement-cancellation calls fail with HTTP 503. */
    public void failNextCancelAgreement(int times) {
        this.failNextCancelAgreementTimes = times;
    }

    public void registerAgreement(String agreementNo) {
        agreements.put(agreementNo, "SIGNED");
    }

    public String agreementStatus(String agreementNo) {
        return agreements.get(agreementNo);
    }

    public void attachAgreementToTrade(String outTradeNo, String agreementNo) {
        StubTrade trade = trades.get(outTradeNo);
        if (trade == null) {
            throw new IllegalArgumentException("unknown trade " + outTradeNo);
        }
        agreements.put(agreementNo, "SIGNED");
        trade.agreementNo = agreementNo;
    }

    public void closeRefusesWithAlreadyPaid(boolean value) {
        this.closeRefusesWithAlreadyPaid = value;
    }

    public void refundFailsNext(boolean value) {
        this.refundFailsNext = value;
    }

    public void reset() {
        trades.clear();
        refunds.clear();
        agreements.clear();
        requests.clear();
        hiddenFromBill.clear();
        extraBillTrades.clear();
        extraBillRefunds.clear();
        failNextPrepayTimes = 0;
        failNextDebitTimes = 0;
        failNextCancelAgreementTimes = 0;
        closeRefusesWithAlreadyPaid = false;
        refundFailsNext = false;
    }

    public StubTrade trade(String outTradeNo) {
        return trades.get(outTradeNo);
    }

    public StubRefund refund(String outRefundNo) {
        return refunds.get(outRefundNo);
    }

    public void markPaid(String outTradeNo) {
        StubTrade trade = trades.get(outTradeNo);
        if (trade == null) {
            throw new IllegalArgumentException("unknown trade " + outTradeNo);
        }
        trade.status = "PAID";
        trade.paidAt = Instant.now();
    }

    public void markClosed(String outTradeNo) {
        StubTrade trade = trades.get(outTradeNo);
        if (trade != null) {
            trade.status = "CLOSED";
        }
    }

    /** Marks an in-flight refund FAILED on the channel side (so a retry can be accepted). */
    public void failRefund(String outRefundNo) {
        StubRefund refund = refunds.get(outRefundNo);
        if (refund != null) {
            refund.status = "FAILED";
        }
    }

    public void completeRefund(String outRefundNo) {
        StubRefund refund = refunds.get(outRefundNo);
        if (refund != null) {
            refund.status = "SUCCESS";
        }
    }

    public void hideFromBill(String outTradeNo) {
        hiddenFromBill.add(outTradeNo);
    }

    public void addExtraBillTrade(String outTradeNo, long amountFen, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tradeNo", "vpt_extra_" + outTradeNo);
        row.put("outTradeNo", outTradeNo);
        row.put("amountFen", amountFen);
        row.put("status", status);
        row.put("paidAt", Instant.now().toString());
        row.put("createdAt", Instant.now().toString());
        extraBillTrades.add(row);
    }

    public void addExtraBillRefund(String outRefundNo, String tradeNo, long amountFen, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("refundNo", "vpr_extra_" + outRefundNo);
        row.put("outRefundNo", outRefundNo);
        row.put("tradeNo", tradeNo);
        row.put("amountFen", amountFen);
        row.put("status", status);
        row.put("createdAt", Instant.now().toString());
        row.put("finishedAt", Instant.now().toString());
        extraBillRefunds.add(row);
    }

    public int billTotalFen(LocalDate date) {
        Instant from = date.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        Instant to = date.plusDays(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        int total = 0;
        for (StubTrade trade : trades.values()) {
            if ("PAID".equals(trade.status)
                    && trade.paidAt != null
                    && !trade.paidAt.isBefore(from)
                    && trade.paidAt.isBefore(to)) {
                total += (int) trade.amountFen;
            }
        }
        return total;
    }

    /** Fires a properly signed callback to the gateway webhook for a PAID trade. */
    public HttpResponse<String> fireTradePaidCallback(int gatewayPort, String outTradeNo, PrivateKey platformKey)
            throws Exception {
        StubTrade trade = trades.get(outTradeNo);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notifyId", "vpnt_" + randomHex(12));
        payload.put("eventType", "TRADE_PAID");
        payload.put("tradeNo", trade.tradeNo);
        payload.put("outTradeNo", outTradeNo);
        payload.put("amountFen", trade.amountFen);
        if (trade.agreementNo != null) {
            payload.put("agreementNo", trade.agreementNo);
        }
        payload.put("status", "PAID");
        payload.put("occurredAt", Instant.now().toString());
        return postCallback(
                gatewayPort,
                MAPPER.writeValueAsString(payload),
                "p1",
                System.currentTimeMillis(),
                randomHex(12),
                platformKey);
    }

    public HttpResponse<String> fireTradeClosedCallback(int gatewayPort, String outTradeNo, PrivateKey platformKey)
            throws Exception {
        StubTrade trade = trades.get(outTradeNo);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notifyId", "vpnt_" + randomHex(12));
        payload.put("eventType", "TRADE_CLOSED");
        payload.put("tradeNo", trade.tradeNo);
        payload.put("outTradeNo", outTradeNo);
        payload.put("amountFen", trade.amountFen);
        payload.put("status", "CLOSED");
        payload.put("occurredAt", Instant.now().toString());
        return postCallback(
                gatewayPort,
                MAPPER.writeValueAsString(payload),
                "p1",
                System.currentTimeMillis(),
                randomHex(12),
                platformKey);
    }

    public HttpResponse<String> fireRefundSuccessCallback(
            int gatewayPort, String outTradeNo, String outRefundNo, PrivateKey platformKey) throws Exception {
        StubTrade trade = trades.get(outTradeNo);
        StubRefund refund = refunds.get(outRefundNo);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notifyId", "vpnt_" + randomHex(12));
        payload.put("eventType", "REFUND_SUCCESS");
        payload.put("tradeNo", trade.tradeNo);
        payload.put("outTradeNo", outTradeNo);
        payload.put("refundNo", refund.refundNo);
        payload.put("outRefundNo", outRefundNo);
        payload.put("refundAmountFen", refund.amountFen);
        payload.put("amountFen", trade.amountFen);
        payload.put("status", "SUCCESS");
        payload.put("occurredAt", Instant.now().toString());
        return postCallback(
                gatewayPort,
                MAPPER.writeValueAsString(payload),
                "p1",
                System.currentTimeMillis(),
                randomHex(12),
                platformKey);
    }

    public static HttpResponse<String> postCallback(
            int gatewayPort, String payloadJson, String kid, long timestamp, String nonce, PrivateKey signingKey)
            throws Exception {
        String signContent = timestamp + "\n" + nonce + "\n" + payloadJson;
        String signature = VirtualPaySigner.sign(signContent, signingKey);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + gatewayPort + "/api/webhooks/payment/virtualpay"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-VP-Kid", kid)
                .header("X-VP-Timestamp", String.valueOf(timestamp))
                .header("X-VP-Nonce", nonce)
                .header("X-VP-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(payloadJson, StandardCharsets.UTF_8))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HEX.formatHex(buffer);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new CapturedRequest(exchange.getRequestMethod(), path, body));
        try (exchange) {
            if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/vp/v1/bills/")) {
                handleBill(
                        exchange,
                        path.substring("/vp/v1/bills/".length()),
                        exchange.getRequestURI().getRawQuery());
                return;
            }
            JsonNode request = MAPPER.readTree(body);
            Map<String, String> params = new TreeMap<>();
            request.fields()
                    .forEachRemaining(
                            entry -> params.put(entry.getKey(), entry.getValue().asText()));
            String kid = params.getOrDefault("kid", "");
            String canonical = VirtualPaySigner.canonical(params);
            String signature = request.path("sign").asText("");
            if (!"m1".equals(kid) || !VirtualPaySigner.verify(canonical, signature, merchantPublicKey)) {
                sendJson(exchange, 401, Map.of("code", "SIGNATURE_INVALID", "message", "签名校验失败"));
                return;
            }
            switch (path) {
                case "/vp/v1/trades" -> handleCreateTrade(exchange, request);
                case "/vp/v1/trades/query" -> handleQueryTrade(exchange, request);
                case "/vp/v1/trades/close" -> handleCloseTrade(exchange, request);
                case "/vp/v1/agreements/debit" -> handleDebit(exchange, request);
                case "/vp/v1/agreements/cancel" -> handleCancelAgreement(exchange, request);
                case "/vp/v1/refunds" -> handleRefund(exchange, request);
                case "/vp/v1/refunds/query" -> handleQueryRefund(exchange, request);
                default -> sendJson(exchange, 404, Map.of("code", "NOT_FOUND", "message", "unknown path"));
            }
        } catch (RuntimeException e) {
            sendJson(exchange, 500, Map.of("code", "STUB_ERROR", "message", String.valueOf(e.getMessage())));
        }
    }

    private void handleCreateTrade(HttpExchange exchange, JsonNode request) throws IOException {
        if (failNextPrepayTimes > 0) {
            failNextPrepayTimes--;
            sendJson(exchange, 503, Map.of("code", "CHANNEL_BUSY", "message", "simulated failure"));
            return;
        }
        String outTradeNo = request.path("outTradeNo").asText();
        long amountFen = request.path("amountFen").asLong();
        StubTrade existing = trades.get(outTradeNo);
        if (existing != null) {
            if (existing.amountFen != amountFen) {
                sendJson(exchange, 409, Map.of("code", "TRADE_EXISTS_AMOUNT_MISMATCH", "message", "amount mismatch"));
                return;
            }
            sendJson(exchange, 200, success(tradeData(existing)));
            return;
        }
        StubTrade trade = new StubTrade();
        trade.tradeNo = "vpt_" + randomHex(10);
        trade.outTradeNo = outTradeNo;
        trade.amountFen = amountFen;
        trade.status = "CREATED";
        trade.expireAt = Instant.parse(request.path("expireAt").asText());
        trades.put(outTradeNo, trade);
        sendJson(exchange, 200, success(tradeData(trade)));
    }

    private void handleQueryTrade(HttpExchange exchange, JsonNode request) throws IOException {
        StubTrade trade = trades.get(request.path("outTradeNo").asText());
        if (trade == null) {
            sendJson(exchange, 404, Map.of("code", "TRADE_NOT_FOUND", "message", "missing"));
            return;
        }
        sendJson(exchange, 200, success(tradeData(trade)));
    }

    private void handleCloseTrade(HttpExchange exchange, JsonNode request) throws IOException {
        StubTrade trade = trades.get(request.path("outTradeNo").asText());
        if (trade == null) {
            sendJson(exchange, 404, Map.of("code", "TRADE_NOT_FOUND", "message", "missing"));
            return;
        }
        if ("PAID".equals(trade.status)) {
            sendJson(exchange, 409, Map.of("code", "TRADE_ALREADY_PAID", "message", "paid"));
            return;
        }
        if (closeRefusesWithAlreadyPaid) {
            trade.status = "PAID";
            trade.paidAt = Instant.now();
            sendJson(exchange, 409, Map.of("code", "TRADE_ALREADY_PAID", "message", "paid race"));
            return;
        }
        trade.status = "CLOSED";
        sendJson(exchange, 200, success(tradeData(trade)));
    }

    private void handleDebit(HttpExchange exchange, JsonNode request) throws IOException {
        String agreementNo = request.path("agreementNo").asText();
        String outTradeNo = request.path("outTradeNo").asText();
        long amountFen = request.path("amountFen").asLong();
        String status = agreements.get(agreementNo);
        if (status == null) {
            sendJson(exchange, 404, Map.of("code", "AGREEMENT_NOT_FOUND", "message", "missing agreement"));
            return;
        }
        if (!"SIGNED".equals(status)) {
            sendJson(exchange, 409, Map.of("code", "AGREEMENT_NOT_ACTIVE", "message", "agreement cancelled"));
            return;
        }
        if (failNextDebitTimes > 0) {
            failNextDebitTimes--;
            sendJson(exchange, 503, Map.of("code", "CHANNEL_BUSY", "message", "simulated debit failure"));
            return;
        }
        StubTrade existing = trades.get(outTradeNo);
        if (existing != null) {
            if (existing.amountFen != amountFen) {
                sendJson(exchange, 409, Map.of("code", "TRADE_EXISTS_AMOUNT_MISMATCH", "message", "amount mismatch"));
                return;
            }
            sendJson(exchange, 200, success(tradeData(existing)));
            return;
        }
        StubTrade trade = new StubTrade();
        trade.tradeNo = "vpt_" + randomHex(10);
        trade.outTradeNo = outTradeNo;
        trade.amountFen = amountFen;
        trade.status = "PAID";
        trade.paidAt = Instant.now();
        trade.agreementNo = agreementNo;
        trades.put(outTradeNo, trade);
        sendJson(exchange, 200, success(tradeData(trade)));
    }

    private void handleCancelAgreement(HttpExchange exchange, JsonNode request) throws IOException {
        if (failNextCancelAgreementTimes > 0) {
            failNextCancelAgreementTimes--;
            sendJson(exchange, 503, Map.of("code", "CHANNEL_BUSY", "message", "simulated cancel failure"));
            return;
        }
        String agreementNo = request.path("agreementNo").asText();
        if (!agreements.containsKey(agreementNo)) {
            sendJson(exchange, 404, Map.of("code", "AGREEMENT_NOT_FOUND", "message", "missing agreement"));
            return;
        }
        agreements.put(agreementNo, "CANCELLED");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agreementNo", agreementNo);
        data.put("status", "CANCELLED");
        sendJson(exchange, 200, success(data));
    }

    private void handleRefund(HttpExchange exchange, JsonNode request) throws IOException {
        String outRefundNo = request.path("outRefundNo").asText();
        String outTradeNo = request.path("outTradeNo").asText();
        long refundAmount = request.path("refundAmountFen").asLong();
        StubTrade trade = trades.get(outTradeNo);
        if (trade == null) {
            sendJson(exchange, 404, Map.of("code", "TRADE_NOT_FOUND", "message", "missing"));
            return;
        }
        StubRefund existing = refunds.get(outRefundNo);
        if (existing != null) {
            if (existing.amountFen != refundAmount || !existing.outTradeNo.equals(outTradeNo)) {
                sendJson(exchange, 409, Map.of("code", "REFUND_EXISTS_AMOUNT_MISMATCH", "message", "mismatch"));
                return;
            }
            sendJson(exchange, 200, success(refundData(existing)));
            return;
        }
        if (!"PAID".equals(trade.status)) {
            sendJson(exchange, 409, Map.of("code", "TRADE_NOT_PAID", "message", "not paid"));
            return;
        }
        long active = refunds.values().stream()
                .filter(r -> r.outTradeNo.equals(outTradeNo) && !"FAILED".equals(r.status))
                .mapToLong(r -> r.amountFen)
                .sum();
        if (active + refundAmount > trade.amountFen) {
            sendJson(exchange, 409, Map.of("code", "REFUND_EXCEEDS_PAID_AMOUNT", "message", "exceeds"));
            return;
        }
        StubRefund refund = new StubRefund();
        refund.refundNo = "vpr_" + randomHex(10);
        refund.outRefundNo = outRefundNo;
        refund.outTradeNo = outTradeNo;
        refund.amountFen = refundAmount;
        refund.status = refundFailsNext ? "FAILED" : "PROCESSING";
        refundFailsNext = false;
        refunds.put(outRefundNo, refund);
        sendJson(exchange, 200, success(refundData(refund)));
    }

    private void handleQueryRefund(HttpExchange exchange, JsonNode request) throws IOException {
        StubRefund refund = refunds.get(request.path("outRefundNo").asText());
        if (refund == null) {
            sendJson(exchange, 404, Map.of("code", "REFUND_NOT_FOUND", "message", "missing"));
            return;
        }
        sendJson(exchange, 200, success(refundData(refund)));
    }

    private void handleBill(HttpExchange exchange, String billDate, String rawQuery) throws IOException {
        LocalDate date;
        try {
            date = LocalDate.parse(billDate);
        } catch (RuntimeException e) {
            sendJson(exchange, 400, Map.of("code", "INVALID_PARAM", "message", "bad date"));
            return;
        }
        Map<String, String> params = new TreeMap<>();
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int idx = pair.indexOf('=');
                params.put(decode(pair.substring(0, idx)), decode(pair.substring(idx + 1)));
            }
        }
        params.put("billDate", billDate);
        String canonical = VirtualPaySigner.canonical(params);
        if (!"m1".equals(params.get("kid"))
                || !VirtualPaySigner.verify(canonical, params.getOrDefault("sign", ""), merchantPublicKey)) {
            sendJson(exchange, 401, Map.of("code", "SIGNATURE_INVALID", "message", "bad bill signature"));
            return;
        }
        Instant from = date.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        Instant to = date.plusDays(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        List<Map<String, Object>> tradeRows = new ArrayList<>();
        for (StubTrade trade : trades.values()) {
            if (hiddenFromBill.contains(trade.outTradeNo)) {
                continue;
            }
            boolean inDay = (trade.paidAt != null && !trade.paidAt.isBefore(from) && trade.paidAt.isBefore(to))
                    || (trade.createdAt != null && !trade.createdAt.isBefore(from) && trade.createdAt.isBefore(to));
            if (inDay) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("tradeNo", trade.tradeNo);
                row.put("outTradeNo", trade.outTradeNo);
                row.put("amountFen", trade.amountFen);
                row.put("status", trade.status);
                row.put("paidAt", trade.paidAt == null ? null : trade.paidAt.toString());
                row.put("createdAt", trade.createdAt == null ? null : trade.createdAt.toString());
                row.put("agreementNo", trade.agreementNo);
                tradeRows.add(row);
            }
        }
        tradeRows.addAll(extraBillTrades);
        List<Map<String, Object>> refundRows = new ArrayList<>();
        for (StubRefund refund : refunds.values()) {
            if ("SUCCESS".equals(refund.status)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("refundNo", refund.refundNo);
                row.put("outRefundNo", refund.outRefundNo);
                row.put("tradeNo", "vpt_" + refund.outTradeNo);
                row.put("amountFen", refund.amountFen);
                row.put("status", refund.status);
                row.put("createdAt", Instant.now().toString());
                row.put("finishedAt", Instant.now().toString());
                refundRows.add(row);
            }
        }
        refundRows.addAll(extraBillRefunds);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("billDate", billDate);
        content.put("trades", tradeRows);
        content.put("refunds", refundRows);
        String checksum = sha256(MAPPER.writeValueAsString(content));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("billDate", billDate);
        data.put("content", content);
        data.put("checksum", checksum);
        sendJson(exchange, 200, success(data));
    }

    private static Map<String, Object> tradeData(StubTrade trade) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tradeNo", trade.tradeNo);
        data.put("outTradeNo", trade.outTradeNo);
        data.put("amountFen", trade.amountFen);
        data.put("status", trade.status);
        data.put("payUrl", "http://127.0.0.1:8090/vp/cashier/" + trade.tradeNo);
        data.put("expireAt", trade.expireAt == null ? null : trade.expireAt.toString());
        data.put("paidAt", trade.paidAt == null ? null : trade.paidAt.toString());
        data.put("agreementNo", trade.agreementNo);
        return data;
    }

    private static Map<String, Object> refundData(StubRefund refund) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("refundNo", refund.refundNo);
        data.put("outRefundNo", refund.outRefundNo);
        data.put("tradeNo", "vpt_" + refund.outTradeNo);
        data.put("amountFen", refund.amountFen);
        data.put("status", refund.status);
        return data;
    }

    private static Map<String, Object> success(Object data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "SUCCESS");
        body.put("message", "OK");
        body.put("data", data);
        return body;
    }

    private static void sendJson(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String decode(String value) {
        return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String sha256(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public static final class StubTrade {
        public String tradeNo;
        public String outTradeNo;
        public long amountFen;
        public String status;
        public String agreementNo;
        public Instant expireAt;
        public Instant paidAt;
        public Instant createdAt = Instant.now();
    }

    public static final class StubRefund {
        public String refundNo;
        public String outRefundNo;
        public String outTradeNo;
        public long amountFen;
        public String status;
    }

    public record CapturedRequest(String method, String path, String body) {}
}
