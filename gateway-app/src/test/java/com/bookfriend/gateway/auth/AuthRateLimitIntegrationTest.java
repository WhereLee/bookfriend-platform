package com.bookfriend.gateway.auth;

import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

/** Credential endpoints are fronted by fixed-window Redis limits (fail-closed when Redis is down). */
@Tag("integration")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "bf.gateway.auth.rate-limit.login-per-minute=3",
            "bf.gateway.auth.rate-limit.register-per-minute=2",
            "bf.gateway.auth.rate-limit.window-seconds=60"
        })
@ActiveProfiles("test")
@AutoConfigureObservability
class AuthRateLimitIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    UserMapper userMapper;

    @Autowired
    WalletMapper walletMapper;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    JdbcTemplate jdbc;

    private final List<String> emails = new ArrayList<>();

    @BeforeEach
    void clearAuthWindows() {
        var keys = redis.keys("bf:gw:auth:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @AfterEach
    void cleanUp() {
        for (String email : emails) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM users WHERE email = ?", Long.class, email);
            ids.forEach(id -> DbCleanup.deleteUser(jdbc, id));
        }
    }

    @Test
    void registerIsLimitedPerClientIp() throws Exception {
        HttpResponse<String> first =
                postJson(port, "/api/auth/register", null, body(uniqueEmail("rl-reg"), "Reader#Passw0rd"));
        HttpResponse<String> second =
                postJson(port, "/api/auth/register", null, body(uniqueEmail("rl-reg"), "Reader#Passw0rd"));
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(second.statusCode()).isEqualTo(201);
        String blockedEmail = uniqueEmail("rl-reg");
        HttpResponse<String> third = postJson(port, "/api/auth/register", null, body(blockedEmail, "Reader#Passw0rd"));
        assertThat(third.statusCode()).isEqualTo(429);
        assertThat(json(third.body()).get("error").get("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(third.headers().firstValue("Retry-After")).isPresent();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email = ?", Integer.class, blockedEmail))
                .isZero();
    }

    @Test
    void loginIsLimitedPerIpAndEmailWhileOtherEmailsStayUnaffected() throws Exception {
        String email = createUserDirectly("rl-login");
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpResponse<String> wrong = postJson(port, "/api/auth/login", null, body(email, "Wrong#Passw0rd"));
            assertThat(wrong.statusCode()).isEqualTo(401);
            assertThat(json(wrong.body()).get("error").get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        }
        HttpResponse<String> blocked = postJson(port, "/api/auth/login", null, body(email, "Wrong#Passw0rd"));
        assertThat(blocked.statusCode()).isEqualTo(429);
        assertThat(json(blocked.body()).get("error").get("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(blocked.headers().firstValue("Retry-After")).isPresent();

        String otherEmail = createUserDirectly("rl-login-other");
        HttpResponse<String> other = postJson(port, "/api/auth/login", null, body(otherEmail, "Wrong#Passw0rd"));
        assertThat(other.statusCode()).isEqualTo(401);
        assertThat(json(other.body()).get("error").get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
    }

    private String createUserDirectly(String prefix) {
        String email = uniqueEmail(prefix);
        emails.add(email);
        UserRow user = new UserRow();
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode("Reader#Passw0rd"));
        user.setRole("READER");
        user.setStatus("ACTIVE");
        user.setCreatedAt(Instant.now());
        user.setUpdatedAt(Instant.now());
        userMapper.insert(user);
        WalletRow wallet = new WalletRow();
        wallet.setUserId(user.getId());
        wallet.setUpdatedAt(Instant.now());
        walletMapper.insert(wallet);
        return email;
    }

    private static String body(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }
}
