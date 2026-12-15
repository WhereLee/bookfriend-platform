package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

public final class MockPayChannelClient {

    private static final String DEFAULT_CONTROL = """
            {"callbackDelayMillis":0,"duplicateCallbacks":0,"failCallbackAttempts":0,
             "autoCompleteRefunds":true,"refundCompletionDelayMillis":300,
             "nextRefundOutcome":null,"deliveryEnabled":true}
            """.replaceAll("\\s+", "");

    public record Response(int status, String body) {

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private final String baseUrl;
    private final String secret;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public MockPayChannelClient(String baseUrl, String secret) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret;
    }

    public Response get(String pathAndQuery) {
        return send("GET", pathAndQuery, null);
    }

    public Response post(String pathAndQuery, String json) {
        return send("POST", pathAndQuery, json == null ? "" : json);
    }

    public Response control() {
        return get("/channel/test/control");
    }

    public Response setControl(String json) {
        return post("/channel/test/control", json);
    }

    public Response resetControl() {
        return setControl(DEFAULT_CONTROL);
    }

    public Response confirmPayment(String channelPaymentNo, String result, String reason) {
        return post("/channel/payments/" + channelPaymentNo + "/confirm",
                confirmBody(result, reason));
    }

    public Response getPayment(String channelPaymentNo) {
        return get("/channel/payments/" + channelPaymentNo);
    }

    public Response getPaymentByMerchant(String merchantPaymentNo) {
        return get("/channel/payments/by-merchant/" + merchantPaymentNo);
    }

    public Response completeRefund(String channelRefundNo, String result, String reason) {
        return post("/channel/refunds/" + channelRefundNo + "/complete",
                confirmBody(result, reason));
    }

    public Response getRefund(String channelRefundNo) {
        return get("/channel/refunds/" + channelRefundNo);
    }

    public Response getRefundByMerchant(String merchantRefundNo) {
        return get("/channel/refunds/by-merchant/" + merchantRefundNo);
    }

    public String actuator(String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "text/plain")
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("mockpay actuator 返回 status="
                        + response.statusCode() + " path=" + path);
            }
            return response.body();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("mockpay actuator 调用被中断 path=" + path,
                    interrupted);
        } catch (Exception error) {
            throw new IllegalStateException("mockpay actuator 调用失败 path=" + path, error);
        }
    }

    private static String confirmBody(String result, String reason) {
        return "{\"result\":\"" + result + "\",\"reason\":"
                + (reason == null ? "null" : "\"" + reason + "\"") + "}";
    }

    private Response send(String method, String target, String body) {
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = HmacSigner.sign(secret, method, target, timestamp, nonce, payload);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + target))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .header(PaymentChannelProtocol.TS_HEADER, timestamp)
                .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                .header(PaymentChannelProtocol.SIG_HEADER, signature);
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        }
        try {
            HttpResponse<String> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(response.statusCode(), response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("mockpay 渠道调用被中断 " + method + " " + target,
                    interrupted);
        } catch (Exception error) {
            throw new IllegalStateException("mockpay 渠道调用失败 " + method + " " + target, error);
        }
    }
}
