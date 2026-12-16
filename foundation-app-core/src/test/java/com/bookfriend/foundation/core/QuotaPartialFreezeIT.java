package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = "bookfriend.quota.allow-partial-freeze=true")
@Testcontainers
class QuotaPartialFreezeIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-quota-partial-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private AccountService accounts;

    @Autowired
    private WalletService wallet;

    @Autowired
    private QuotaService quota;

    @Autowired
    private Clock clock;

    @Test
    void partialFreezeSwitchKeepsLegacyClampingForCompatibility() {
        User user = accounts.register("partialfreeze", "Password123", "partialfreeze");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(user.id(), 960001L, 50, now));

        Reservation reservation = quota.reserve(user.id(), "pf-session", "pf-msg", "chat", 80);
        assertEquals(50, reservation.reservedCredits());
        assertEquals(0, wallet.account(user.id()).availableCredits());
        assertEquals(50, wallet.account(user.id()).frozenCredits());
        quota.release(reservation.reservationNo());
        assertEquals(50, wallet.account(user.id()).availableCredits());
    }
}
