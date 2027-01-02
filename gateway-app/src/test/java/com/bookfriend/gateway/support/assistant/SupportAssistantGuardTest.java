package com.bookfriend.gateway.support.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.config.SupportAssistantProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SUP-13: per-operator rate limit, circuit breaker and short-TTL result cache. */
class SupportAssistantGuardTest {

    @Test
    void rateLimitThrows429AfterThePerMinuteBudget() {
        SupportAssistantProperties properties = new SupportAssistantProperties();
        properties.setRateLimitPerMinute(2);
        MutableClock clock = new MutableClock(Instant.parse("2027-01-02T10:00:00Z"));
        SupportAssistantGuard guard = new SupportAssistantGuard(properties, clock);

        guard.checkRateLimit(7L);
        guard.checkRateLimit(7L);
        assertThatThrownBy(() -> guard.checkRateLimit(7L))
                .isInstanceOf(ApiException.class)
                .satisfies(
                        e -> assertThat(((ApiException) e).retryAfterSeconds()).isEqualTo(60));
        // Another operator keeps their own budget.
        guard.checkRateLimit(8L);
        // The window resets with the next minute.
        clock.set(Instant.parse("2027-01-02T10:01:00Z"));
        guard.checkRateLimit(7L);
    }

    @Test
    void circuitOpensAfterConsecutiveFailuresAndClosesAfterCooldown() {
        SupportAssistantProperties properties = new SupportAssistantProperties();
        properties.setCircuitFailureThreshold(3);
        properties.setCircuitOpenSeconds(60);
        MutableClock clock = new MutableClock(Instant.parse("2027-01-02T10:00:00Z"));
        SupportAssistantGuard guard = new SupportAssistantGuard(properties, clock);

        assertThat(guard.llmAllowed()).isTrue();
        guard.recordLlmFailure();
        guard.recordLlmFailure();
        assertThat(guard.llmAllowed()).isTrue();
        guard.recordLlmFailure();
        assertThat(guard.llmAllowed()).isFalse();

        clock.set(Instant.parse("2027-01-02T10:01:01Z"));
        assertThat(guard.llmAllowed()).isTrue();
        guard.recordLlmSuccess();
        guard.recordLlmFailure();
        // A success resets the failure streak, so one failure does not re-open the circuit.
        assertThat(guard.llmAllowed()).isTrue();
    }

    @Test
    void cachedResultsExpireAfterTheConfiguredTtl() {
        SupportAssistantProperties properties = new SupportAssistantProperties();
        properties.setCacheTtlSeconds(15);
        MutableClock clock = new MutableClock(Instant.parse("2027-01-02T10:00:00Z"));
        SupportAssistantGuard guard = new SupportAssistantGuard(properties, clock);
        AssistantDraft draft = new AssistantDraft("文本", List.of("EXPLAIN_BILLING"));

        assertThat(guard.getCached("k")).isNull();
        guard.putCached("k", "LLM", "stub", false, "OK", draft, List.of("ticket"));
        assertThat(guard.getCached("k")).isNotNull();
        assertThat(guard.getCached("k").draft().text()).isEqualTo("文本");

        clock.set(Instant.parse("2027-01-02T10:00:16Z"));
        assertThat(guard.getCached("k")).isNull();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant value) {
            this.now = value;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
