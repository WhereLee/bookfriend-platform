package com.bookfriend.foundation.core.mq;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
public class DltAdminService {

    private final KafkaTemplate<String, String> kafka;
    private final String bootstrapServers;
    private final String topic;
    private final int maxLimit;

    public DltAdminService(KafkaTemplate<String, String> kafka,
                           @Value("${spring.kafka.bootstrap-servers:kafka:9092}")
                           String bootstrapServers,
                           @Value("${bookfriend.mq.topic:bookfriend.events}") String topic,
                           @Value("${bookfriend.mq.dlt-admin-max-limit:100}") int maxLimit) {
        this.kafka = kafka;
        this.bootstrapServers = bootstrapServers;
        this.topic = topic;
        this.maxLimit = Math.max(1, maxLimit);
    }

    public List<DltMessage> peek(int limit) {
        int safeLimit = Math.min(maxLimit, Math.max(1, limit));
        List<DltMessage> messages = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = consumer(safeLimit)) {
            consumer.subscribe(List.of(topic + ".DLT"));
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (messages.size() < safeLimit && System.nanoTime() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(400));
                if (records.isEmpty()) {
                    if (!messages.isEmpty()) {
                        break;
                    }
                    continue;
                }
                for (ConsumerRecord<String, String> record : records) {
                    messages.add(new DltMessage(record.topic(), record.partition(), record.offset(),
                            record.key(), record.value()));
                    if (messages.size() >= safeLimit) {
                        break;
                    }
                }
            }
            return messages;
        }
    }

    public int replay(int limit) {
        List<DltMessage> messages = peek(limit);
        int count = 0;
        for (DltMessage message : messages) {
            try {
                kafka.send(topic, message.key(), message.value()).get(5, TimeUnit.SECONDS);
                count++;
            } catch (Exception error) {
                if (error instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("DLT 重放失败: " + error.getMessage(), error);
            }
        }
        return count;
    }

    private KafkaConsumer<String, String> consumer(int limit) {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("group.id", "bookfriend-dlt-admin-" + UUID.randomUUID());
        properties.put("enable.auto.commit", "false");
        properties.put("auto.offset.reset", "earliest");
        properties.put("max.poll.records", Math.max(1, limit));
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        return new KafkaConsumer<>(properties);
    }

    public record DltMessage(String topic, int partition, long offset, String key, String value) {
    }
}
