package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.config.ChannelSecrets;
import com.bookfriend.foundation.mockpay.domain.CallbackDelivery;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class CallbackSender {

    public record SendResult(boolean delivered, String error, String signature) {
    }

    private final String callbackSecret;
    private final long readTimeoutMs;
    private final Clock clock;
    private final HttpClient http;

    public CallbackSender(ChannelSecrets secrets, ChannelProperties properties, Clock clock) {
        this.callbackSecret = secrets.callbackSecret();
        this.readTimeoutMs = Math.max(100L, properties.getCallback().getReadTimeoutMs());
        this.clock = clock;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(
                        Math.max(100L, properties.getCallback().getConnectTimeoutMs())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public SendResult send(CallbackDelivery delivery) {
        byte[] payload = delivery.payloadJson().getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(Instant.now(clock).getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = null;
        try {
            String target = PaymentChannelProtocol.callbackTarget(delivery.targetUrl());
            signature = HmacSigner.sign(callbackSecret, "POST", target, timestamp, nonce, payload);
            HttpRequest request = HttpRequest.newBuilder(URI.create(delivery.targetUrl()))
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(PaymentChannelProtocol.TS_HEADER, timestamp)
                    .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                    .header(PaymentChannelProtocol.SIG_HEADER, signature)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .build();
            HttpResponse<byte[]> response = http.send(request,
                    HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new SendResult(true, null, signature);
            }
            return new SendResult(false, "HTTP_" + status + summarize(response.body()), signature);
        } catch (HttpTimeoutException timeout) {
            return new SendResult(false, "TIMEOUT", signature);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new SendResult(false, "INTERRUPTED", signature);
        } catch (IOException failure) {
            String detail = failure.getMessage() == null ? "" : ":" + failure.getMessage();
            return new SendResult(false, "IO_ERROR:" + failure.getClass().getSimpleName() + detail,
                    signature);
        } catch (RuntimeException error) {
            return new SendResult(false, "ERROR:" + error.getClass().getSimpleName(), signature);
        }
    }

    private static String summarize(byte[] body) {
        if (body == null || body.length == 0) {
            return "";
        }
        String text = new String(body, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) {
            return "";
        }
        return ":" + (text.length() > 200 ? text.substring(0, 200) : text);
    }
}
