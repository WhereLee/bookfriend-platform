package com.bookfriend.gateway.payment.web;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.service.PaymentWebhookService;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import net.logstash.logback.argument.StructuredArguments;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Channel callback endpoint ({@code POST /api/webhooks/payment/virtualpay}). Anonymous at the
 * filter-chain level; authenticity comes from RSA2 signature verification in the webhook service.
 * Responds {@code {"code":"SUCCESS"}} on success and a non-SUCCESS code otherwise so the channel
 * retries according to its schedule.
 */
@RestController
@Tag(name = "Payment Webhooks", description = "支付渠道回调（RSA2 验签）")
@SecurityRequirements
public class PaymentWebhookController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PaymentWebhookController.class);

    private static final long MAX_BODY_BYTES = 64 * 1024;

    private final PaymentWebhookService webhookService;
    private final PaymentProperties properties;

    public PaymentWebhookController(PaymentWebhookService webhookService, PaymentProperties properties) {
        this.webhookService = webhookService;
        this.properties = properties;
    }

    @PostMapping("/api/webhooks/payment/virtualpay")
    public ResponseEntity<Map<String, String>> handle(HttpServletRequest request) throws IOException {
        if (!"virtualpay".equals(properties.getChannel())) {
            return ResponseEntity.status(404).body(Map.of("code", "CHANNEL_DISABLED"));
        }
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.status(413).body(Map.of("code", "PAYLOAD_TOO_LARGE"));
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes((int) MAX_BODY_BYTES + 1);
        }
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(413).body(Map.of("code", "PAYLOAD_TOO_LARGE"));
        }
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            headers.put(name.toLowerCase(java.util.Locale.ROOT), request.getHeader(name));
        }
        try {
            webhookService.handle(body, headers, request.getRemoteAddr());
            return ResponseEntity.ok(Map.of("code", "SUCCESS"));
        } catch (ApiException e) {
            return ResponseEntity.status(e.errorCode().httpStatus().value())
                    .body(Map.of("code", e.errorCode().code(), "message", e.getMessage()));
        } catch (RuntimeException e) {
            // PAY-19: an unexpected failure must keep the channel's {"code": ...} contract so the
            // channel retries on 5xx instead of receiving a differently shaped error envelope.
            log.error(
                    "payment webhook failed unexpectedly",
                    StructuredArguments.kv("event", "payment_webhook_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    e);
            return ResponseEntity.status(500).body(Map.of("code", "INTERNAL_ERROR", "message", "internal error"));
        }
    }
}
