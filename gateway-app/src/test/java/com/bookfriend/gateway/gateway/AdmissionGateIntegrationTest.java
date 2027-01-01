package com.bookfriend.gateway.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.redis.RedisScripts;
import com.bookfriend.gateway.config.AdmissionProperties;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.admission.AdmissionGate;
import com.bookfriend.gateway.gateway.admission.AdmissionLease;
import com.bookfriend.gateway.port.EntitlementQuery;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Real Redis tests for the Lua admission gate (RPM/concurrency/TPM/channel) and fail-closed behavior. */
@Tag("integration")
@SpringBootTest(
        properties = {
            "bf.gateway.admission.rpm-limit=3",
            "bf.gateway.admission.tpm-limit=1000",
            "bf.gateway.admission.max-concurrency=2"
        })
@ActiveProfiles("test")
class AdmissionGateIntegrationTest {

    @Autowired
    AdmissionGate gate;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    MeterRegistry meterRegistry;

    @BeforeEach
    void clearKeys() {
        deleteKeys("bf:gw:rl:*");
        deleteKeys("bf:gw:ch:*");
    }

    @Test
    void concurrencyLimitRejectsThirdInFlightAndReleaseRestoresSlot() {
        long userId = 9_100_000_001L;
        AdmissionLease first = gate.acquire(userId, 10);
        AdmissionLease second = gate.acquire(userId, 10);
        assertRateLimited(() -> gate.acquire(userId, 10), "并发");
        gate.release(first, null);
        gate.release(second, null);
        AdmissionLease third = gate.acquire(userId, 10);
        gate.release(third, 10);
        assertThat(meterRegistry
                        .get("bf.gateway.rate.limited")
                        .tag("scope", "concurrency")
                        .counter()
                        .count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void tpmReservationRejectsOverBudgetAndReleaseReconcilesActualTokens() {
        long userId = 9_100_000_002L;
        AdmissionLease lease = gate.acquire(userId, 800);
        assertRateLimited(() -> gate.acquire(userId, 300), "token");
        gate.release(lease, 100);
        AdmissionLease next = gate.acquire(userId, 300);
        gate.release(next, 300);
        assertThat(meterRegistry
                        .get("bf.gateway.rate.limited")
                        .tag("scope", "tpm")
                        .counter()
                        .count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void rpmWindowRejectsFourthRequestWithinTheSameMinute() {
        long userId = 9_100_000_003L;
        for (int i = 0; i < 3; i++) {
            AdmissionLease lease = gate.acquire(userId, 1);
            gate.release(lease, 1);
        }
        assertThatThrownBy(() -> gate.acquire(userId, 1)).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(ex.retryAfterSeconds()).isBetween(1, 60);
        });
        assertThat(meterRegistry
                        .get("bf.gateway.rate.limited")
                        .tag("scope", "rpm")
                        .counter()
                        .count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void channelLimiterCapsConcurrentAttemptsPerChannel() {
        long channelId = 777_001L;
        assertThat(gate.tryAcquireChannel(channelId, 2)).isTrue();
        assertThat(gate.tryAcquireChannel(channelId, 2)).isTrue();
        assertThat(gate.tryAcquireChannel(channelId, 2)).isFalse();
        gate.releaseChannel(channelId);
        gate.releaseChannel(channelId);
        assertThat(gate.tryAcquireChannel(channelId, 2)).isTrue();
        gate.releaseChannel(channelId);
    }

    @Test
    void unreachableRedisFailsClosedWithDependencyUnavailable() {
        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory("127.0.0.1", 6399);
        connectionFactory.afterPropertiesSet();
        try {
            StringRedisTemplate brokenTemplate = new StringRedisTemplate(connectionFactory);
            brokenTemplate.afterPropertiesSet();
            AdmissionProperties properties = new AdmissionProperties();
            GatewayProperties gatewayProperties = new GatewayProperties();
            EntitlementQuery noPlans = new EntitlementQuery() {
                @Override
                public boolean isModelAllowed(long userId, String modelId) {
                    return false;
                }

                @Override
                public PlanLimits activePlanLimits(long userId) {
                    return null;
                }

                @Override
                public EntitlementSnapshot snapshot(long userId) {
                    return new EntitlementSnapshot(null, null);
                }
            };
            AdmissionGate brokenGate = new AdmissionGate(
                    brokenTemplate,
                    properties,
                    noPlans,
                    gatewayProperties,
                    new RedisScripts(),
                    new GatewayMetrics(new SimpleMeterRegistry()),
                    Clock.systemUTC());
            assertThatThrownBy(() -> brokenGate.acquire(9_100_000_009L, 10))
                    .isInstanceOfSatisfying(ApiException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                        assertThat(ex.errorCode().httpStatus().value()).isEqualTo(503);
                    });
        } finally {
            connectionFactory.destroy();
        }
    }

    private static void assertRateLimited(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String messagePart) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(ex.errorCode().httpStatus().value()).isEqualTo(429);
            assertThat(ex.getMessage()).contains(messagePart);
            assertThat(ex.retryAfterSeconds()).isNotNull().isBetween(1, 60);
        });
    }

    private void deleteKeys(String pattern) {
        var keys = redis.keys(pattern);
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }
}
