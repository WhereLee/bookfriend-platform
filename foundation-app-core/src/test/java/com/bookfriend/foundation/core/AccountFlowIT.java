package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.service.RefreshTokenService;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AccountFlowIT {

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
    static void datasource(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RefreshTokenService refreshTokens;

    @Test
    void purgeExpiredRefreshTokensDeletesOnlyExpiredRows() {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO acct_refresh_tokens
                    (id, user_id, family_id, token_hash, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, "expired-refresh-id", 900001L, "fam-expired", "c".repeat(64),
                now.minusHours(1), now.minusDays(8));
        jdbc.update("""
                INSERT INTO acct_refresh_tokens
                    (id, user_id, family_id, token_hash, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, "valid-refresh-id", 900001L, "fam-valid", "d".repeat(64),
                now.plusHours(1), now);

        int purged = refreshTokens.purgeExpired(now);

        assertTrue(purged >= 1);
        assertEquals(0, countTokens("expired-refresh-id"));
        assertEquals(1, countTokens("valid-refresh-id"));
    }

    private int countTokens(String id) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM acct_refresh_tokens WHERE id = ?", Integer.class, id);
        return count == null ? 0 : count;
    }

    @Test
    void accountLifecycle() throws Exception {
        String registerBody = """
                {"username":"alice","password":"Password123","displayName":"Alice"}
                """;
        String registered = perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(registerBody), 201);
        String registerRefresh = JsonPath.read(registered, "$.refreshToken");

        String duplicate = perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(registerBody), 409);
        assertContains(duplicate, "USERNAME_TAKEN");

        String wrong = perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"alice","password":"WrongPass123"}
                        """), 401);
        assertContains(wrong, "AUTH_FAILED");

        String loginBody = """
                {"username":"alice","password":"Password123"}
                """;
        String loggedIn = perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).content(loginBody), 200);
        String loginAccess = JsonPath.read(loggedIn, "$.accessToken");

        perform(post("/api/auth/change-password")
                .header("Authorization", "Bearer " + loginAccess)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"currentPassword":"Password123","newPassword":"Password456"}
                        """), 204);
        mvc.perform(get("/api/orders").header("Authorization", "Bearer " + loginAccess))
                .andExpect(status().isUnauthorized());

        perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).content(loginBody), 401);

        perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + registerRefresh + "\"}"), 401);

        String newLoginBody = """
                {"username":"alice","password":"Password456"}
                """;
        String newLogin = perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON).content(newLoginBody), 200);
        String refresh1 = JsonPath.read(newLogin, "$.refreshToken");

        String rotated = perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refresh1 + "\"}"), 200);
        String refresh2 = JsonPath.read(rotated, "$.refreshToken");

        String reuse = perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refresh1 + "\"}"), 401);
        assertContains(reuse, "TOKEN_REUSE");

        perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + refresh2 + "\"}"), 401);

        perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"bob","password":"short","displayName":"Bob"}
                        """), 422);

        String bob = perform(post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"bob","password":"Password789","displayName":"Bob"}
                        """), 201);
        String bobAccess = JsonPath.read(bob, "$.accessToken");
        perform(post("/api/auth/logout")
                .header("Authorization", "Bearer " + bobAccess), 204);
        mvc.perform(get("/api/orders").header("Authorization", "Bearer " + bobAccess))
                .andExpect(status().isUnauthorized());
    }

    private String perform(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        return mvc.perform(request)
                .andExpect(status().is(expectedStatus))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    private static void assertContains(String body, String fragment) {
        assertTrue(body.contains(fragment), () -> "expected " + fragment + " in " + body);
    }
}
