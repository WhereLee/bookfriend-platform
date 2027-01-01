package com.bookfriend.gateway;

import static com.bookfriend.gateway.support.WebTestSupport.attachAppender;
import static com.bookfriend.gateway.support.WebTestSupport.detachAppender;
import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

/** Boots the real application against real MySQL/Redis (test profile) and checks M0 plumbing. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class GatewayBootstrapIntegrationTest {

    @LocalServerPort
    int port;

    @Test
    void healthEndpointIsPublicAndReportsUp() throws Exception {
        HttpResponse<String> response = get(port, "/actuator/health", null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = json(response.body());
        assertThat(body.get("status").asText()).isEqualTo("UP");
    }

    @Test
    void protectedRouteReturnsJson401EnvelopeWithTraceId() throws Exception {
        String traceId = "abcdef0123456789abcdef0123456789";
        HttpResponse<String> response = get(port, "/api/not-yet-implemented", traceId);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("X-Trace-Id")).contains(traceId);
        JsonNode body = json(response.body());
        assertThat(body.get("error").get("code").asText()).isEqualTo("TOKEN_INVALID");
        assertThat(body.get("error").get("message").asText()).isNotBlank();
        assertThat(body.get("error").get("traceId").asText()).isEqualTo(traceId);
    }

    @Test
    void unsafeTraceIdIsReplacedWithGeneratedId() throws Exception {
        HttpResponse<String> response = get(port, "/api/not-yet-implemented", "bad id with spaces");
        assertThat(response.statusCode()).isEqualTo(401);
        String generated = response.headers().firstValue("X-Trace-Id").orElse("");
        assertThat(generated).matches("[0-9a-f]{32}");
        assertThat(json(response.body()).get("error").get("traceId").asText()).isEqualTo(generated);
    }

    @Test
    void prometheusAndMetricsEndpointsRequireAuthenticationByDefault() throws Exception {
        // AUTH-8 / OPS-12: metrics are not anonymous by default; the scrape path must authenticate.
        HttpResponse<String> prometheus = get(port, "/actuator/prometheus", null);
        assertThat(prometheus.statusCode()).isIn(401, 403);
        HttpResponse<String> metrics = get(port, "/actuator/metrics", null);
        assertThat(metrics.statusCode()).isIn(401, 403);
    }

    @Test
    void accessLogCapturesStructuredFieldsAndTraceId() throws Exception {
        String loggerName = "com.bookfriend.gateway.common.log.RequestLoggingFilter";
        ListAppender<ILoggingEvent> appender = attachAppender(loggerName);
        try {
            String traceId = "abcdef0123456789abcdef0123456789";
            get(port, "/api/not-yet-implemented", traceId);
            waitUntil(
                    () -> appender.list.stream()
                            .anyMatch(e -> "http_request_completed".equals(e.getFormattedMessage())
                                    && traceId.equals(e.getMDCPropertyMap().get("traceId"))),
                    2000);
            ILoggingEvent event = appender.list.stream()
                    .filter(e -> "http_request_completed".equals(e.getFormattedMessage()))
                    .filter(e -> traceId.equals(e.getMDCPropertyMap().get("traceId")))
                    .findFirst()
                    .orElseThrow();

            LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
            net.logstash.logback.encoder.LogstashEncoder encoder = new net.logstash.logback.encoder.LogstashEncoder();
            encoder.setContext(context);
            encoder.setCustomFields("{\"service\":\"gateway-app\"}");
            encoder.start();
            try {
                JsonNode json = json(new String(encoder.encode(event), StandardCharsets.UTF_8));
                assertThat(json.get("event").asText()).isEqualTo("http_request_completed");
                assertThat(json.get("outcome").asText()).isEqualTo("rejected");
                assertThat(json.get("status").asInt()).isEqualTo(401);
                assertThat(json.get("path").asText()).isEqualTo("/api/not-yet-implemented");
                assertThat(json.get("method").asText()).isEqualTo("GET");
                assertThat(json.get("durationMs").asLong()).isGreaterThanOrEqualTo(0);
                assertThat(json.get("traceId").asText()).isEqualTo(traceId);
                assertThat(json.get("service").asText()).isEqualTo("gateway-app");
                assertThat(json.toString()).doesNotContain("authorization", "password", "api_key");
            } finally {
                encoder.stop();
            }
        } finally {
            detachAppender(loggerName, appender);
        }
    }
}
