package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentCallbackMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Webhook front door: RSA2 verification (adapter), nonce replay guard (Redis SETNX, fail-closed),
 * idempotent fulfilment and persistent recording of rejected callbacks with alert metrics.
 */
@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String NONCE_KEY_PREFIX = "bf:gw:wh:nonce:";
    private static final Duration NONCE_TTL = Duration.ofSeconds(600);
    private static final String RESULT_REJECTED_SIGNATURE = "REJECTED_SIGNATURE";
    private static final int FIELD_MAX = 64;
    private static final int PAYLOAD_MAX_CHARS = 8192;
    private static final Set<String> UNVERIFIED_EVENT_TYPES =
            Set.of("TRADE_PAID", "TRADE_CLOSED", "REFUND_SUCCESS", "REFUND_FAILED");

    private final PaymentChannelRegistry channelRegistry;
    private final PaymentFulfillmentService fulfillmentService;
    private final PaymentCallbackMapper callbackMapper;
    private final PaymentProperties properties;
    private final GatewayMetrics metrics;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final TransactionTemplate requiresNew;

    public PaymentWebhookService(
            PaymentChannelRegistry channelRegistry,
            PaymentFulfillmentService fulfillmentService,
            PaymentCallbackMapper callbackMapper,
            PaymentProperties properties,
            GatewayMetrics metrics,
            ObjectMapper objectMapper,
            StringRedisTemplate redis,
            PlatformTransactionManager transactionManager) {
        this.channelRegistry = channelRegistry;
        this.fulfillmentService = fulfillmentService;
        this.callbackMapper = callbackMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Verifies and processes one callback; throws {@link ApiException} with a non-SUCCESS code when rejected. */
    public void handle(byte[] rawBody, Map<String, String> headers) {
        handle(rawBody, headers, null);
    }

    /**
     * Same as {@link #handle(byte[], Map)} with the caller's IP for rejection-record throttling.
     */
    public void handle(byte[] rawBody, Map<String, String> headers, String clientIp) {
        String payloadHash = sha256Hex(rawBody);
        String payloadText = new String(rawBody, StandardCharsets.UTF_8);
        PaymentChannel channel = channelRegistry.current();
        PaymentChannel.CallbackEvent event;
        try {
            event = channel.verifyAndParseCallback(rawBody, headers);
        } catch (ApiException e) {
            recordUnverifiedRejection(rawBody, payloadHash, payloadText, e, clientIp);
            metrics.paymentCallbackInvalid("SIGNATURE");
            metrics.paymentCallback("REJECTED");
            throw e;
        }
        String nonce = header(headers, "X-VP-Nonce");
        try {
            Boolean fresh = redis.opsForValue().setIfAbsent(NONCE_KEY_PREFIX + nonce, "1", NONCE_TTL);
            if (!Boolean.TRUE.equals(fresh)) {
                metrics.paymentCallbackInvalid("REPLAY");
                metrics.paymentCallback("REJECTED");
                log.warn(
                        "payment callback rejected: replayed nonce",
                        StructuredArguments.kv("event", "payment_callback_rejected"),
                        StructuredArguments.kv("outcome", "rejected"),
                        StructuredArguments.kv("reason", "REPLAY_DETECTED"),
                        StructuredArguments.kv("notifyId", event.notifyId()));
                throw new ApiException(ErrorCode.PAYMENT_REPLAY_DETECTED);
            }
        } catch (DataAccessException e) {
            log.warn(
                    "redis unavailable during payment callback verification",
                    StructuredArguments.kv("event", "dependency_degraded"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("dependency", "redis"),
                    StructuredArguments.kv("detail", e.getClass().getSimpleName()));
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        try {
            try {
                PaymentFulfillmentService.CallbackOutcome outcome =
                        fulfillmentService.processVerifiedCallback(event, payloadHash, payloadText);
                metrics.paymentCallback(
                        outcome == PaymentFulfillmentService.CallbackOutcome.IDEMPOTENT ? "DUPLICATE" : "PROCESSED");
                log.info(
                        "payment callback processed",
                        StructuredArguments.kv("event", "payment_callback_processed"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("notifyId", event.notifyId()),
                        StructuredArguments.kv("eventType", event.eventType()),
                        StructuredArguments.kv("orderNo", event.outTradeNo()),
                        StructuredArguments.kv(
                                "duplicate", outcome == PaymentFulfillmentService.CallbackOutcome.IDEMPOTENT));
            } catch (CallbackRejectedException rejected) {
                recordVerifiedRejection(event, payloadHash, payloadText, rejected);
                metrics.paymentCallbackInvalid(rejected.result());
                metrics.paymentCallback("REJECTED");
                log.warn(
                        "payment callback rejected by business validation",
                        StructuredArguments.kv("event", "payment_callback_rejected"),
                        StructuredArguments.kv("outcome", "rejected"),
                        StructuredArguments.kv("reason", rejected.result()),
                        StructuredArguments.kv("notifyId", event.notifyId()),
                        StructuredArguments.kv("orderNo", event.outTradeNo()),
                        StructuredArguments.kv("orderNo", event.outTradeNo()));
                throw new ApiException(rejected.errorCode(), rejected.getMessage());
            }
        } catch (RuntimeException e) {
            // PAY-10: the nonce is only consumed once processing succeeds; release it on any failure
            // so the channel's retry with the same notify id is not rejected as a replay.
            try {
                redis.delete(NONCE_KEY_PREFIX + nonce);
            } catch (RuntimeException ignored) {
                // redis unavailable: nonce expires via TTL
            }
            throw e;
        }
    }

    private void recordUnverifiedRejection(
            byte[] rawBody, String payloadHash, String payloadText, ApiException cause, String clientIp) {
        if (!allowRejectionRecord(clientIp)) {
            // PAY-NEW-1: per-IP throttle keeps an anonymous flood from filling payment_callbacks;
            // the rejection itself is still returned to the caller.
            log.warn(
                    "payment callback rejection flood: audit row skipped",
                    StructuredArguments.kv("event", "payment_callback_reject_throttled"),
                    StructuredArguments.kv("outcome", "throttled"),
                    StructuredArguments.kv("clientIp", clientIp));
            return;
        }
        JsonNode node = parseQuietly(rawBody);
        String notifyId = cap(node == null ? "" : node.path("notifyId").asText(""), FIELD_MAX);
        if (notifyId.isBlank()) {
            notifyId = "invalid_" + payloadHash.substring(0, 24);
        }
        // PAY-NEW-1: the event type of an unverified body is only kept when it is a known constant;
        // anything else collapses to UNKNOWN so an anonymous caller cannot write arbitrary values.
        String rawEventType = node == null ? "" : node.path("eventType").asText("");
        String eventType = UNVERIFIED_EVENT_TYPES.contains(rawEventType) ? rawEventType : "UNKNOWN";
        String tradeNo = cap(node == null ? "" : node.path("tradeNo").asText(""), FIELD_MAX);
        // Oversized unverified payloads are not retained: the payload hash is the audit anchor and
        // without this cap an unauthenticated caller could push unbounded JSON into one column.
        String payloadJson = payloadTooLarge(payloadText) ? null : payloadText;
        insertRejectedCallback(
                eventType, notifyId, tradeNo, false, payloadHash, payloadJson, RESULT_REJECTED_SIGNATURE);
        log.warn(
                "payment callback rejected: signature or payload invalid",
                StructuredArguments.kv("event", "payment_callback_rejected"),
                StructuredArguments.kv("outcome", "rejected"),
                StructuredArguments.kv("reason", cause.errorCode().code()),
                StructuredArguments.kv("notifyId", notifyId));
    }

    private void recordVerifiedRejection(
            PaymentChannel.CallbackEvent event,
            String payloadHash,
            String payloadText,
            CallbackRejectedException rejected) {
        insertRejectedCallback(
                cap(event.eventType(), FIELD_MAX),
                cap(event.notifyId(), FIELD_MAX),
                cap(event.tradeNo() == null ? "" : event.tradeNo(), FIELD_MAX),
                true,
                payloadHash,
                payloadTooLarge(payloadText) ? null : payloadText,
                rejected.result());
    }

    private void insertRejectedCallback(
            String eventType,
            String notifyId,
            String tradeNo,
            boolean signatureValid,
            String payloadHash,
            String payloadJson,
            String result) {
        try {
            requiresNew.executeWithoutResult(status -> {
                try {
                    callbackMapper.insert(
                            properties.getChannel(),
                            eventType,
                            notifyId,
                            tradeNo,
                            signatureValid,
                            payloadHash,
                            payloadJson,
                            result,
                            java.time.Instant.now());
                } catch (DuplicateKeyException duplicate) {
                    // An existing row (processed or rejected) already anchors this notify id.
                }
            });
        } catch (DuplicateKeyException duplicate) {
            // An existing row (processed or rejected) already anchors this notify id.
        } catch (RuntimeException e) {
            // Recording a rejected callback must not fail silently: a lost audit row for a rejected
            // webhook is how mismatched callbacks disappear without a trace. Surface it as a 500 so
            // the channel retries and the alerting layer sees the failure metric.
            log.error(
                    "failed to persist rejected payment callback",
                    StructuredArguments.kv("event", "payment_callback_record_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("notifyId", notifyId),
                    e);
            throw e;
        }
    }

    private static final String REJECT_LIMIT_KEY_PREFIX = "bf:gw:wh:reject:";
    private static final int REJECT_LIMIT_PER_MINUTE = 120;

    private boolean allowRejectionRecord(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return true;
        }
        try {
            String key = REJECT_LIMIT_KEY_PREFIX + clientIp;
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, Duration.ofSeconds(60));
            }
            return count == null || count <= REJECT_LIMIT_PER_MINUTE;
        } catch (RuntimeException e) {
            // Redis unavailable: prefer keeping the audit row over dropping it.
            return true;
        }
    }

    private static String cap(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    private static boolean payloadTooLarge(String payloadText) {
        return payloadText != null && payloadText.length() > PAYLOAD_MAX_CHARS;
    }

    private JsonNode parseQuietly(byte[] rawBody) {
        try {
            JsonNode node = objectMapper.readTree(rawBody);
            return node != null && node.isObject() ? node : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static String header(Map<String, String> headers, String name) {
        String exact = headers.get(name);
        if (exact != null) {
            return exact;
        }
        return headers.get(name.toLowerCase(java.util.Locale.ROOT));
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
