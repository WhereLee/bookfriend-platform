package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** RocketMQ settings ({@code bf.gateway.mq.*}); enabled explicitly per profile. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.mq")
public class MqProperties {

    private boolean enabled = false;

    @NotBlank
    private String nameServer = "127.0.0.1:9876";

    @NotBlank
    private String producerGroup = "bf_gateway_producer";

    @NotBlank
    private String consumerGroup = "bf_gateway_consumer";

    @NotBlank
    private String paymentTopic = "bf_payment_events";

    @NotBlank
    private String settlementRetryTopic = "bf_settlement_retry";

    @Min(100)
    private long sendTimeoutMs = 3000;

    @Min(1)
    private int relayBatchSize = 50;

    @Min(1)
    private int relayMaxAttempts = 10;

    @Min(1)
    private int consumerMaxReconsumeTimes = 16;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getNameServer() {
        return nameServer;
    }

    public void setNameServer(String nameServer) {
        this.nameServer = nameServer;
    }

    public String getProducerGroup() {
        return producerGroup;
    }

    public void setProducerGroup(String producerGroup) {
        this.producerGroup = producerGroup;
    }

    public String getConsumerGroup() {
        return consumerGroup;
    }

    public void setConsumerGroup(String consumerGroup) {
        this.consumerGroup = consumerGroup;
    }

    public String getPaymentTopic() {
        return paymentTopic;
    }

    public void setPaymentTopic(String paymentTopic) {
        this.paymentTopic = paymentTopic;
    }

    public String getSettlementRetryTopic() {
        return settlementRetryTopic;
    }

    public void setSettlementRetryTopic(String settlementRetryTopic) {
        this.settlementRetryTopic = settlementRetryTopic;
    }

    public long getSendTimeoutMs() {
        return sendTimeoutMs;
    }

    public void setSendTimeoutMs(long sendTimeoutMs) {
        this.sendTimeoutMs = sendTimeoutMs;
    }

    public int getRelayBatchSize() {
        return relayBatchSize;
    }

    public void setRelayBatchSize(int relayBatchSize) {
        this.relayBatchSize = relayBatchSize;
    }

    public int getRelayMaxAttempts() {
        return relayMaxAttempts;
    }

    public void setRelayMaxAttempts(int relayMaxAttempts) {
        this.relayMaxAttempts = relayMaxAttempts;
    }

    public int getConsumerMaxReconsumeTimes() {
        return consumerMaxReconsumeTimes;
    }

    public void setConsumerMaxReconsumeTimes(int consumerMaxReconsumeTimes) {
        this.consumerMaxReconsumeTimes = consumerMaxReconsumeTimes;
    }
}
