package com.bookfriend.gateway.common;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.logstash.logback.argument.StructuredArguments;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/** Verifies the structured JSON log shape used in production (fields, MDC traceId, no secrets). */
class JsonLogEncodingTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void encodesStructuredEventAndMdcAsJson() throws Exception {
        LoggerContext context = new LoggerContext();
        LogstashEncoder encoder = new LogstashEncoder();
        encoder.setContext(context);
        encoder.setCustomFields("{\"service\":\"gateway-app\",\"env\":\"test\",\"version\":\"0.1.0\"}");
        encoder.start();

        MDC.put("traceId", "trace-abc-12345678");
        try {
            LoggingEvent event = new LoggingEvent();
            event.setLoggerContext(context);
            event.setLoggerName("com.bookfriend.gateway.sample");
            event.setLevel(Level.INFO);
            event.setThreadName("virtual-1");
            event.setTimeStamp(System.currentTimeMillis());
            event.setMessage("http_request_completed");
            event.setArgumentArray(new Object[] {
                StructuredArguments.kv("event", "http_request_completed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("durationMs", 12)
            });
            event.setMDCPropertyMap(Map.of("traceId", "trace-abc-12345678"));

            byte[] encoded = encoder.encode(event);
            JsonNode json = objectMapper.readTree(new String(encoded, StandardCharsets.UTF_8));

            assertThat(json.get("service").asText()).isEqualTo("gateway-app");
            assertThat(json.get("env").asText()).isEqualTo("test");
            assertThat(json.get("message").asText()).isEqualTo("http_request_completed");
            assertThat(json.get("level").asText()).isEqualTo("INFO");
            assertThat(json.get("traceId").asText()).isEqualTo("trace-abc-12345678");
            assertThat(json.get("event").asText()).isEqualTo("http_request_completed");
            assertThat(json.get("outcome").asText()).isEqualTo("ok");
            assertThat(json.get("durationMs").asInt()).isEqualTo(12);
            assertThat(json.has("@timestamp")).isTrue();
            assertThat(json.toString()).doesNotContain("password", "authorization", "api_key");
        } finally {
            MDC.clear();
            encoder.stop();
        }
    }
}
