package com.bookfriend.gateway.notify.mq;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.MqProperties;
import com.bookfriend.gateway.gateway.service.ChatBillingService;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Idempotent RocketMQ consumer for {@code bf_payment_events} (payment notifications) and
 * {@code bf_settlement_retry} (settlement replay). Failures return {@code RECONSUME_LATER} so the
 * broker retries and eventually routes to {@code %DLQ%<consumerGroup>}.
 */
@Component
@ConditionalOnProperty(prefix = "bf.gateway.mq", name = "enabled", havingValue = "true")
public class GatewayMessageListener implements MessageListenerConcurrently {

    private static final Logger log = LoggerFactory.getLogger(GatewayMessageListener.class);

    private final ObjectMapper objectMapper;
    private final NotificationService notificationService;
    private final ChatBillingService chatBillingService;
    private final MqProperties properties;
    private final GatewayMetrics metrics;

    public GatewayMessageListener(
            ObjectMapper objectMapper,
            NotificationService notificationService,
            ChatBillingService chatBillingService,
            MqProperties properties,
            GatewayMetrics metrics) {
        this.objectMapper = objectMapper;
        this.notificationService = notificationService;
        this.chatBillingService = chatBillingService;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        for (MessageExt message : messages) {
            try {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                dispatch(message.getTopic(), message.getKeys(), body);
                metrics.mqConsumed(message.getTopic());
                log.info(
                        "mq message consumed",
                        StructuredArguments.kv("event", "mq_message_consumed"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("topic", message.getTopic()),
                        StructuredArguments.kv("keys", message.getKeys()),
                        StructuredArguments.kv("reconsumeTimes", message.getReconsumeTimes()));
            } catch (Exception e) {
                metrics.mqConsumeFailed(message.getTopic());
                log.error(
                        "mq message consumption failed; will be redelivered",
                        StructuredArguments.kv("event", "mq_message_failed"),
                        StructuredArguments.kv("outcome", "failed"),
                        StructuredArguments.kv("topic", message.getTopic()),
                        StructuredArguments.kv("keys", message.getKeys()),
                        StructuredArguments.kv("reconsumeTimes", message.getReconsumeTimes()),
                        e);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        }
        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }

    /** Visible for tests: handles one message body idempotently. */
    public void dispatch(String topic, String keys, String body) throws Exception {
        JsonNode payload = objectMapper.readTree(body);
        if (properties.getPaymentTopic().equals(topic)) {
            handlePaymentEvent(payload);
        } else if (properties.getSettlementRetryTopic().equals(topic)) {
            handleSettlementRetry(payload);
        } else {
            log.warn(
                    "mq message on unmapped topic ignored",
                    StructuredArguments.kv("event", "mq_message_ignored"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("topic", topic));
        }
    }

    private void handlePaymentEvent(JsonNode payload) {
        String eventType = payload.path("eventType").asText("");
        if ("PAYMENT_SUCCEEDED".equals(eventType)) {
            notificationService.paymentSucceeded(
                    payload.path("orderNo").asText(),
                    payload.path("userId").asLong(),
                    payload.path("amountFen").asLong(),
                    payload.path("includedMicros").asLong(),
                    payload.path("productCode").asText());
            return;
        }
        if ("PAYMENT_REFUNDED".equals(eventType)) {
            log.info(
                    "refund event acknowledged (no inbox notification by product decision)",
                    StructuredArguments.kv("event", "mq_payment_refunded_ack"),
                    StructuredArguments.kv("orderNo", payload.path("orderNo").asText()));
            return;
        }
        log.warn(
                "unknown payment event type acknowledged",
                StructuredArguments.kv("event", "mq_message_ignored"),
                StructuredArguments.kv("outcome", "rejected"),
                StructuredArguments.kv("eventType", eventType));
    }

    private void handleSettlementRetry(JsonNode payload) {
        String requestId = payload.path("requestId").asText("");
        if (requestId.isBlank()) {
            throw new IllegalArgumentException("settlement retry payload without requestId");
        }
        chatBillingService.replaySettlement(
                requestId,
                payload.path("userId").asLong(),
                payload.path("promptTokens").asLong(),
                payload.path("completionTokens").asLong(),
                payload.path("usageSource").asText("ESTIMATED"),
                payload.path("status").asText("COMPLETED"),
                payload.hasNonNull("errorCode") ? payload.get("errorCode").asText() : null,
                payload.hasNonNull("upstreamStatus")
                        ? payload.get("upstreamStatus").asInt()
                        : null,
                payload.hasNonNull("ttftMs") ? payload.get("ttftMs").asInt() : null,
                payload.path("totalMs").asInt(0),
                payload.path("costMicros").asLong(0));
    }
}
