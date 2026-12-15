package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.core.recon.ReconService;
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ReconFlowIT {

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
    private ReconService recon;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Test
    void reconDetectsMismatchWithoutRepair() {
        User user = accounts.register("reconuser", "Password123", "recon");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8801, 100, now);
        var reservation = quota.reserve(user.id(), "s-recon", "m-1", "chat", 50);
        quota.settle(user.id(), new QuotaService.UsageCommand(reservation.reservationNo(),
                "SUCCESS", 4000, 0, 0, 0, 0, 1, 0, 0, "chat", now, null, null));

        ReconService.Report healthy = recon.run("test");
        assertEquals("OK", healthy.status());
        assertEquals(96, wallet.account(user.id()).availableCredits());

        jdbc.update("""
                INSERT INTO wlt_token_entries (txn_id, account_code, direction, amount_credits)
                VALUES (0, 'USER_CREDIT', 'C', 50)
                """);
        ReconService.Report broken = recon.run("test");
        assertEquals("MISMATCH", broken.status());
        assertTrue(broken.diffJson().contains("\"ok\":false"));
        assertEquals("MISMATCH", recon.latestStatus());
        assertEquals(96, wallet.account(user.id()).availableCredits());
    }
}
