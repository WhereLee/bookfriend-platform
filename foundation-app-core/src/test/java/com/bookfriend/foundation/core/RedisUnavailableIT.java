package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.service.FlashSaleExceptions;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RedisUnavailableIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-uploads-");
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
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> "1");
        registry.add("spring.data.redis.timeout", () -> "300ms");
        registry.add("spring.data.redis.connect-timeout", () -> "300ms");
        registry.add("bookfriend.mq.enabled", () -> "false");
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private AccountService accounts;

    @Autowired
    private ProductService products;

    @Autowired
    private WalletService wallet;

    @Autowired
    private FlashSaleService flashSales;

    @Autowired
    private QuotaService quota;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private Clock clock;

    @Test
    void flashSaleAndQuotaFallBackToDatabaseWhenRedisIsUnavailable() {
        User first = accounts.register("redis-down-1", "Password123", "redis-down-1");
        User second = accounts.register("redis-down-2", "Password123", "redis-down-2");
        User third = accounts.register("redis-down-3", "Password123", "redis-down-3");
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("redis-down-pack", "降级商品", 100, 100);
        Activity activity = flashSales.create(pack.id(), "降级秒杀", 0, 2, 1,
                now.minusMinutes(1), now.plusHours(1));

        var firstOrder = flashSales.purchase(first.id(), activity.id(), "redis-down-order-1");
        var secondOrder = flashSales.purchase(second.id(), activity.id(), "redis-down-order-2");
        assertTrue(firstOrder.id() > 0);
        assertTrue(secondOrder.id() > 0);
        assertThrows(FlashSaleExceptions.SoldOutException.class,
                () -> flashSales.purchase(third.id(), activity.id(), "redis-down-order-3"));
        assertEquals(2, flashSales.get(activity.id()).sold());
        double degraded = metrics.find("flashsale_redis_degraded_total").counters().stream()
                .mapToDouble(counter -> counter.count()).sum();
        assertTrue(degraded >= 1.0);

        assertTrue(wallet.issueOrderCredits(third.id(), 9901, 100, now));
        var reservation = quota.reserve(third.id(), "redis-down-session", "m-1", "chat", 10);
        assertEquals(10, reservation.reservedCredits());
        var settled = quota.settle(third.id(), new QuotaService.UsageCommand(
                reservation.reservationNo(), "SUCCESS", 2000, 1000, 0, 0, 0, 1, 0, 0,
                "chat", now, null, null));
        assertEquals("SETTLED", settled.status());
        assertEquals(4, settled.actualCredits());
        assertEquals(96, wallet.account(third.id()).availableCredits());
        double cacheDegraded = metrics.find("cache_operations_total").counters().stream()
                .filter(counter -> "degraded".equals(counter.getId().getTag("result")))
                .mapToDouble(counter -> counter.count()).sum();
        assertTrue(cacheDegraded >= 1.0);
    }
}
