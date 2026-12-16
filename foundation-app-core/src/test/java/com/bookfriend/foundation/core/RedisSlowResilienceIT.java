package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.resilience.CircuitBreaker;
import com.bookfriend.foundation.common.resilience.RedisResilience;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import com.bookfriend.foundation.quota.service.PricingCache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = {
        "bookfriend.redis-resilience.slow-threshold-ms=40",
        "bookfriend.redis-resilience.window-size=4",
        "bookfriend.redis-resilience.failure-threshold=2",
        "bookfriend.redis-resilience.open-millis=1500",
        "bookfriend.redis-resilience.max-concurrent=8",
        "bookfriend.mq.enabled=false"
})
@Testcontainers
class RedisSlowResilienceIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-redis-slow-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @MockitoBean
    private StringRedisTemplate redis;

    @Autowired
    private RedisResilience resilience;

    @Autowired
    private PricingCache pricingCache;

    @Autowired
    private PricingMapper pricingMapper;

    @Autowired
    private AccountService accounts;

    @Autowired
    private ProductService products;

    @Autowired
    private FlashSaleService flashSales;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private Clock clock;

    @Test
    @SuppressWarnings("unchecked")
    void slowPricingCacheOpensCircuitAndFallsBackToDatabase() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(invocation -> {
            sleep(80);
            return null;
        });
        doAnswer(invocation -> {
            sleep(80);
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        LocalDateTime now = LocalDateTime.now(clock);

        PricingRule first = pricingCache.findDefault(pricingMapper, now);
        PricingRule second = pricingCache.findDefault(pricingMapper, now);
        assertNotNull(first);
        assertNotNull(second);
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("pricing"));
        assertEquals(1.0, gauge("pricing"));
        assertTrue(counter("redis_resilience_degraded_total", "pricing", "slow") >= 4.0);
        verify(ops, times(2)).get(anyString());

        long start = System.nanoTime();
        PricingRule fallback = pricingCache.findDefault(pricingMapper, now);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertNotNull(fallback);
        assertTrue(elapsedMs < 150, "circuit-open fallback took " + elapsedMs + "ms");
        verify(ops, times(2)).get(anyString());
        assertTrue(counter("redis_resilience_rejected_total", "pricing", "circuit_open") >= 2.0);
        assertTrue(counter("cache_operations_total", null, null) >= 1.0);

        sleep(1600);
        doReturn("1|default|default|1|2|2|0").when(ops).get(anyString());
        doNothing().when(ops).set(anyString(), anyString(), any(Duration.class));
        PricingRule recovered = pricingCache.findDefault(pricingMapper, now);
        assertEquals(first, recovered);
        assertEquals(CircuitBreaker.State.CLOSED, resilience.state("pricing"));
        assertEquals(0.0, gauge("pricing"));
        verify(ops, times(3)).get(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void slowFlashSaleCacheOpensCircuitAndFallsBackToDatabase() {
        when(redis.execute(any(), anyList(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    sleep(80);
                    throw new IllegalStateException("slow redis");
                });
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("slow-redis-pack", "慢 Redis 商品", 100, 100);
        Activity activity = flashSales.create(pack.id(), "慢 Redis 秒杀", 0, 10, 5,
                now.minusMinutes(1), now.plusHours(1));
        for (int index = 0; index < 4; index++) {
            User user = accounts.register("slowredis" + index, "Password123", "slowredis");
            assertNotNull(flashSales.purchase(user.id(), activity.id(),
                    "slow-redis-order-" + index));
        }
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("flashsale"));
        verify(redis, times(4)).execute(any(), anyList(), anyString(), anyString(), anyString(),
                anyString());
        assertTrue(counter("redis_resilience_degraded_total", "flashsale",
                "IllegalStateException") >= 4.0);
        assertTrue(counter("flashsale_redis_degraded_total", null, null) >= 4.0);

        User fifth = accounts.register("slowredis4", "Password123", "slowredis");
        long start = System.nanoTime();
        assertNotNull(flashSales.purchase(fifth.id(), activity.id(), "slow-redis-order-4"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(elapsedMs < 150, "circuit-open flash sale took " + elapsedMs + "ms");
        verify(redis, times(4)).execute(any(), anyList(), anyString(), anyString(), anyString(),
                anyString());
        assertTrue(counter("redis_resilience_rejected_total", "flashsale",
                "circuit_open") >= 1.0);

        sleep(1600);
        doReturn(List.of("OK")).when(redis).execute(any(), anyList(), anyString(), anyString(),
                anyString(), anyString());
        User sixth = accounts.register("slowredis5", "Password123", "slowredis");
        assertNotNull(flashSales.purchase(sixth.id(), activity.id(), "slow-redis-order-5"));
        verify(redis, times(5)).execute(any(), anyList(), anyString(), anyString(), anyString(),
                anyString());
        assertEquals(CircuitBreaker.State.CLOSED, resilience.state("flashsale"));
        assertEquals(6, flashSales.get(activity.id()).sold());
    }

    private double counter(String name, String component, String reason) {
        return metrics.find(name).counters().stream()
                .filter(item -> component == null || component.equals(item.getId().getTag("component")))
                .filter(item -> reason == null || reason.equals(item.getId().getTag("reason")))
                .mapToDouble(Counter::count).sum();
    }

    private double gauge(String component) {
        return metrics.find("redis_resilience_state").gauges().stream()
                .filter(item -> component.equals(item.getId().getTag("component")))
                .findFirst().orElseThrow().value();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
