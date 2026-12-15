package com.bookfriend.foundation.core.mq;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class DltAdminService {

    private static final Logger log = LoggerFactory.getLogger(DltAdminService.class);

    private final KafkaTemplate<String, String> kafka;
    private final String bootstrapServers;
    private final String topic;
    private final String replayGroup;
    private final int maxLimit;
    private final JsonMapper json;

    public DltAdminService(KafkaTemplate<String, String> kafka,
                           @Value("${spring.kafka.bootstrap-servers:kafka:9092}")
                           String bootstrapServers,
                           @Value("${bookfriend.mq.topic:bookfriend.events}") String topic,
                           @Value("${bookfriend.mq.dlt-replay-group:bookfriend-dlt-replay}")
                           String replayGroup,
                           @Value("${bookfriend.mq.dlt-admin-max-limit:100}") int maxLimit,
                           JsonMapper json) {
        this.kafka = kafka;
        this.bootstrapServers = bootstrapServers;
        this.topic = topic;
        this.replayGroup = replayGroup;
        this.maxLimit = Math.max(1, maxLimit);
        this.json = json;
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

    public ReplayResult replay(int limit) {
        int safeLimit = Math.min(maxLimit, Math.max(1, limit));
        int replayed = 0;
        int skipped = 0;
        try (KafkaConsumer<String, String> consumer = consumer(safeLimit)) {
            consumer.subscribe(List.of(topic + ".DLT"));
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            boolean seenAny = false;
            while (replayed + skipped < safeLimit && System.nanoTime() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    if (seenAny) {
                        break;
                    }
                    continue;
                }
                seenAny = true;
                for (ConsumerRecord<String, String> record : records) {
                    if (replayed + skipped >= safeLimit) {
                        break;
                    }
                    if (!validEnvelope(record.value())) {
                        skipped++;
                        log.warn("skip malformed DLT message topic={} partition={} offset={}",
                                record.topic(), record.partition(), record.offset());
                        continue;
                    }
                    try {
                        kafka.send(topic, record.key(), record.value()).get(5, TimeUnit.SECONDS);
                        replayed++;
                    } catch (Exception error) {
                        if (error instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                        throw new IllegalStateException("DLT 重放失败: " + error.getMessage(), error);
                    }
                }
                consumer.commitSync();
            }
        }
        return new ReplayResult(replayed, skipped);
    }

    private boolean validEnvelope(String value) {
        try {
            TradeEventEnvelope envelope = json.readValue(value, TradeEventEnvelope.class);
            return envelope != null && envelope.eventId() > 0
                    && envelope.eventType() != null && !envelope.eventType().isBlank();
        } catch (RuntimeException error) {
            return false;
        }
    }

    private KafkaConsumer<String, String> consumer(int limit) {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("group.id", replayGroup);
        properties.put("enable.auto.commit", "false");
        properties.put("auto.offset.reset", "earliest");
        properties.put("max.poll.records", Math.max(1, limit));
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        return new KafkaConsumer<>(properties);
    }

    public record DltMessage(String topic, int partition, long offset, String key, String value) {
    }

    public record ReplayResult(int replayed, int skipped) {
    }
}
