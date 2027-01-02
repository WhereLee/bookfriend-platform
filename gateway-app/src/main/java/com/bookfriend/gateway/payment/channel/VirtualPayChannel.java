package com.bookfriend.gateway.payment.channel;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** First-class payment adapter speaking the signed VirtualPay merchant protocol over HTTP. */
@Component
@ConditionalOnProperty(prefix = "bf.gateway.payment", name = "enabled", havingValue = "true", matchIfMissing = true)
public class VirtualPayChannel implements PaymentChannel {

    public static final String CHANNEL_NAME = "virtualpay";
    public static final String WEBHOOK_PATH = "/api/webhooks/payment/virtualpay";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final String SIGN_TYPE_RSA2 = "RSA2";

    private final PaymentProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final HttpClient httpClient;
    private final PrivateKey merchantPrivateKey;
    private final PublicKey platformPublicKey;

    public VirtualPayChannel(PaymentProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
        PaymentProperties.Virtualpay vp = properties.getVirtualpay();
        this.merchantPrivateKey = VirtualPaySigner.parsePrivateKey(vp.getMerchantPrivateKey());
        this.platformPublicKey = VirtualPaySigner.parsePublicKey(vp.getPlatformPublicKey());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(vp.getConnectTimeoutMs()))
                .build();
    }

    @Override
    public String name() {
        return CHANNEL_NAME;
    }

    @Override
    public PrepayResult prepay(PrepayCommand command) {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("outTradeNo", command.outTradeNo());
        business.put("amountFen", command.amountFen());
        business.put("subject", command.subject());
        business.put("notifyUrl", command.notifyUrl());
        business.put("expireAt", command.expireAt().toString());
        if (command.outUserId() != null) {
            business.put("outUserId", command.outUserId());
        }
        JsonNode data = postSigned("/vp/v1/trades", business, Map.of());
        return new PrepayResult(
                data.path("tradeNo").asText(), data.path("payUrl").asText());
    }

    @Override
    public TradeQueryResult query(String outTradeNo) {
        JsonNode data = postSigned("/vp/v1/trades/query", Map.of("outTradeNo", outTradeNo), Map.of());
        return new TradeQueryResult(
                data.path("tradeNo").asText(),
                data.path("outTradeNo").asText(),
                parseTradeStatus(data.path("status").asText()),
                data.path("amountFen").asLong(),
                parseInstantNullable(data.path("paidAt")),
                textOrNull(data, "agreementNo"));
    }

    @Override
    public CloseResult close(String outTradeNo) {
        try {
            JsonNode data = postSigned("/vp/v1/trades/close", Map.of("outTradeNo", outTradeNo), Map.of());
            if (!"CLOSED".equals(data.path("status").asText())) {
                throw PaymentChannelException.business(
                        "UNEXPECTED_CLOSE_STATUS", data.path("status").asText());
            }
            return new CloseResult(CloseOutcome.CLOSED);
        } catch (PaymentChannelException e) {
            if ("TRADE_ALREADY_PAID".equals(e.code())) {
                return new CloseResult(CloseOutcome.ALREADY_PAID);
            }
            throw e;
        }
    }

    @Override
    public RefundResult refund(RefundCommand command) {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("outRefundNo", command.outRefundNo());
        business.put("outTradeNo", command.outTradeNo());
        business.put("refundAmountFen", command.refundAmountFen());
        business.put("reason", command.reason());
        JsonNode data = postSigned("/vp/v1/refunds", business, Map.of());
        return new RefundResult(
                data.path("refundNo").asText(), data.path("status").asText());
    }

    @Override
    public RefundQueryResult queryRefund(String outRefundNo) {
        JsonNode data = postSigned("/vp/v1/refunds/query", Map.of("outRefundNo", outRefundNo), Map.of());
        return new RefundQueryResult(
                data.path("refundNo").asText(), data.path("status").asText());
    }

    @Override
    public DebitResult autoDebit(DebitCommand command) {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("agreementNo", command.agreementNo());
        business.put("outTradeNo", command.outTradeNo());
        business.put("amountFen", command.amountFen());
        business.put("subject", command.subject());
        business.put("notifyUrl", command.notifyUrl());
        JsonNode data = postSigned("/vp/v1/agreements/debit", business, Map.of());
        return new DebitResult(
                data.path("tradeNo").asText(), data.path("status").asText());
    }

    @Override
    public String cancelAgreement(String agreementNo) {
        JsonNode data = postSigned("/vp/v1/agreements/cancel", Map.of("agreementNo", agreementNo), Map.of());
        return data.path("status").asText();
    }

    @Override
    public CallbackEvent verifyAndParseCallback(byte[] rawBody, Map<String, String> headers) {
        PaymentProperties.Virtualpay vp = properties.getVirtualpay();
        String kid = header(headers, "X-VP-Kid");
        String timestamp = header(headers, "X-VP-Timestamp");
        String nonce = header(headers, "X-VP-Nonce");
        String signature = header(headers, "X-VP-Signature");
        if (kid == null || timestamp == null || nonce == null || signature == null) {
            throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "缺少回调签名头");
        }
        if (!vp.getPlatformKid().equals(kid)) {
            throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "未知回调签名密钥");
        }
        long timestampMillis;
        try {
            timestampMillis = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "回调时间戳不合法");
        }
        if (Math.abs(clock.millis() - timestampMillis) > vp.getTimestampSkewSeconds() * 1000L) {
            throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "回调时间戳超出允许窗口");
        }
        String body = new String(rawBody, StandardCharsets.UTF_8);
        String signContent = timestamp + "\n" + nonce + "\n" + body;
        if (!VirtualPaySigner.verify(signContent, signature, platformPublicKey)) {
            throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "回调签名校验失败");
        }
        try {
            JsonNode node = objectMapper.readTree(rawBody);
            if (node == null || !node.isObject()) {
                throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "回调报文不合法");
            }
            String notifyId = node.path("notifyId").asText("");
            String eventType = node.path("eventType").asText("");
            String outTradeNo = node.path("outTradeNo").asText("");
            if (notifyId.isBlank() || eventType.isBlank() || outTradeNo.isBlank()) {
                throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "回调缺少必要字段");
            }
            return new CallbackEvent(
                    notifyId,
                    eventType,
                    textOrNull(node, "tradeNo"),
                    outTradeNo,
                    node.path("amountFen").asLong(0L),
                    textOrNull(node, "refundNo"),
                    textOrNull(node, "outRefundNo"),
                    node.hasNonNull("refundAmountFen")
                            ? node.get("refundAmountFen").asLong()
                            : null,
                    textOrNull(node, "agreementNo"),
                    textOrNull(node, "status"));
        } catch (IOException e) {
            throw new ApiException(ErrorCode.PAYMENT_SIGNATURE_INVALID, "回调报文不合法");
        }
    }

    @Override
    public ChannelBill fetchBill(LocalDate billDate) {
        PaymentProperties.Virtualpay vp = properties.getVirtualpay();
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("billDate", billDate.toString());
        Map<String, Object> params = signedParams(business, vp);
        String query = params.entrySet().stream()
                .filter(entry -> !"billDate".equals(entry.getKey()))
                .map(entry -> encode(entry.getKey()) + "=" + encode(String.valueOf(entry.getValue())))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/vp/v1/bills/" + billDate + "?" + query))
                .timeout(Duration.ofMillis(vp.getReadTimeoutMs()))
                .GET()
                .build();
        HttpResponse<String> response = send(request);
        JsonNode data = parseEnvelope(response);
        JsonNode content = data.path("content");
        String checksum = data.path("checksum").asText();
        // PAY-13 / D4: fail closed when the channel bill checksum is missing or does not match.
        if (!ChannelBillChecksum.verify(billDate, content, checksum, objectMapper)) {
            throw PaymentChannelException.unavailable("BILL_CHECKSUM_INVALID", "渠道账单校验和校验失败");
        }
        List<BillTrade> trades = new ArrayList<>();
        for (JsonNode node : content.path("trades")) {
            trades.add(new BillTrade(
                    node.path("tradeNo").asText(),
                    node.path("outTradeNo").asText(),
                    node.path("amountFen").asLong(),
                    node.path("status").asText(),
                    parseInstantNullable(node.path("paidAt")),
                    textOrNull(node, "agreementNo")));
        }
        List<BillRefund> refunds = new ArrayList<>();
        for (JsonNode node : content.path("refunds")) {
            refunds.add(new BillRefund(
                    node.path("refundNo").asText(),
                    node.path("outRefundNo").asText(),
                    node.path("tradeNo").asText(),
                    node.path("amountFen").asLong(),
                    node.path("status").asText()));
        }
        return new ChannelBill(billDate, checksum, trades, refunds);
    }

    private JsonNode postSigned(String path, Map<String, Object> business, Map<String, String> extraHeaders) {
        PaymentProperties.Virtualpay vp = properties.getVirtualpay();
        Map<String, Object> params = signedParams(business, vp);
        String json;
        try {
            json = objectMapper.writeValueAsString(params);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize channel request", e);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + path))
                .timeout(Duration.ofMillis(vp.getReadTimeoutMs()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        extraHeaders.forEach(builder::header);
        return parseEnvelope(send(builder.build()));
    }

    private Map<String, Object> signedParams(Map<String, Object> business, PaymentProperties.Virtualpay vp) {
        Map<String, String> forCanonical = new LinkedHashMap<>();
        Map<String, Object> params = new LinkedHashMap<>();
        putParam(params, forCanonical, "appId", vp.getAppId());
        putParam(params, forCanonical, "kid", vp.getMerchantKid());
        putParam(params, forCanonical, "timestamp", String.valueOf(clock.millis()));
        putParam(params, forCanonical, "nonce", randomHex(16));
        putParam(params, forCanonical, "sign_type", SIGN_TYPE_RSA2);
        for (Map.Entry<String, Object> entry : business.entrySet()) {
            if (entry.getValue() != null) {
                putParam(params, forCanonical, entry.getKey(), String.valueOf(entry.getValue()));
            }
        }
        String signature = VirtualPaySigner.sign(VirtualPaySigner.canonical(forCanonical), merchantPrivateKey);
        params.put("sign", signature);
        return params;
    }

    private static void putParam(
            Map<String, Object> params, Map<String, String> forCanonical, String name, String value) {
        params.put(name, value);
        forCanonical.put(name, value);
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw PaymentChannelException.unavailable(
                    "CHANNEL_IO_ERROR", e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw PaymentChannelException.unavailable("CHANNEL_INTERRUPTED", "interrupted");
        }
    }

    private JsonNode parseEnvelope(HttpResponse<String> response) {
        int status = response.statusCode();
        JsonNode body;
        try {
            body = response.body() == null || response.body().isBlank() ? null : objectMapper.readTree(response.body());
        } catch (IOException e) {
            body = null;
        }
        if (status >= 500 || status == 429) {
            throw PaymentChannelException.unavailable("CHANNEL_HTTP_" + status, "channel http " + status);
        }
        if (body == null) {
            throw PaymentChannelException.unavailable("CHANNEL_BAD_RESPONSE", "channel returned no body");
        }
        String code = body.path("code").asText("");
        if (!"SUCCESS".equals(code)) {
            throw PaymentChannelException.business(
                    code.isBlank() ? "CHANNEL_ERROR" : code,
                    body.path("message").asText("channel error"));
        }
        return body.path("data");
    }

    private String baseUrl() {
        String configured = properties.getVirtualpay().getBaseUrl();
        return configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
    }

    private static String header(Map<String, String> headers, String name) {
        String exact = headers.get(name);
        if (exact != null) {
            return exact;
        }
        return headers.get(name.toLowerCase(java.util.Locale.ROOT));
    }

    private static String textOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    private static PaymentChannel.TradeStatus parseTradeStatus(String status) {
        return switch (status) {
            case "CREATED" -> PaymentChannel.TradeStatus.CREATED;
            case "PAID" -> PaymentChannel.TradeStatus.PAID;
            case "CLOSED" -> PaymentChannel.TradeStatus.CLOSED;
            default -> PaymentChannel.TradeStatus.UNKNOWN;
        };
    }

    private static Instant parseInstantNullable(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String text = node.asText("");
        if (text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HEX.formatHex(buffer);
    }
}
