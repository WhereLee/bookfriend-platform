package com.bookfriend.gateway.outbox;

import com.bookfriend.gateway.config.MqProperties;
import java.nio.charset.StandardCharsets;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** RocketMQ producer backed publisher (active only when {@code bf.gateway.mq.enabled=true}). */
@ConditionalOnProperty(prefix = "bf.gateway.mq", name = "enabled", havingValue = "true")
@Component
public class RocketMqOutboxPublisher implements OutboxPublisher {

    private final DefaultMQProducer producer;
    private final MqProperties properties;

    public RocketMqOutboxPublisher(DefaultMQProducer producer, MqProperties properties) {
        this.producer = producer;
        this.properties = properties;
    }

    @Override
    public void publish(String topic, String key, String payloadJson) {
        try {
            Message message = new Message(topic, payloadJson.getBytes(StandardCharsets.UTF_8));
            message.setKeys(key);
            SendResult result = producer.send(message, properties.getSendTimeoutMs());
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException(
                        "rocketmq send not ok: " + (result == null ? "null" : result.getSendStatus()));
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "rocketmq send failed: " + e.getClass().getSimpleName(), e);
        }
    }
}
