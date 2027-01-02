package com.bookfriend.gateway.bootstrap;

import com.bookfriend.gateway.config.MqProperties;
import com.bookfriend.gateway.mq.GatewayMessageListener;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RocketMQ producer/consumer wiring, active only when {@code bf.gateway.mq.enabled=true}
 * (Spring Boot's RocketMQ auto-configuration stays excluded; this is the single explicit setup).
 */
@Configuration
@ConditionalOnProperty(prefix = "bf.gateway.mq", name = "enabled", havingValue = "true")
public class MqConfig {

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQProducer outboxProducer(MqProperties properties) throws MQClientException {
        DefaultMQProducer producer = new DefaultMQProducer(properties.getProducerGroup());
        producer.setNamesrvAddr(properties.getNameServer());
        producer.setSendMsgTimeout((int) Math.min(Integer.MAX_VALUE, properties.getSendTimeoutMs()));
        producer.setRetryTimesWhenSendFailed(0);
        return producer;
    }

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQPushConsumer gatewayConsumer(MqProperties properties, GatewayMessageListener listener)
            throws MQClientException {
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(properties.getConsumerGroup());
        consumer.setNamesrvAddr(properties.getNameServer());
        consumer.subscribe(properties.getPaymentTopic(), "*");
        consumer.subscribe(properties.getSettlementRetryTopic(), "*");
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setMaxReconsumeTimes(properties.getConsumerMaxReconsumeTimes());
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.registerMessageListener(listener);
        return consumer;
    }
}
