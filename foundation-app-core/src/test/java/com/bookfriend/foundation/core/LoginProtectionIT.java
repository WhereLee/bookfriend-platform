package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = {
        "bookfriend.auth.login-protection.max-account-failures=3",
        "bookfriend.auth.login-protection.max-ip-failures=100",
        "bookfriend.auth.login-protection.window-seconds=2"
})
@AutoConfigureMockMvc
@Testcontainers
class LoginProtectionIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-login-protection-");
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

    @Test
    void failedLoginsLockAccountAndRecoverAfterWindow() throws Exception {
        String username = "lock" + System.nanoTime() % 1_000_000_000L;
        register(username, "Password123");
        for (int attempt = 1; attempt <= 3; attempt++) {
            MvcResult wrong = mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(loginBody(username, "WrongPass123")))
                    .andExpect(status().isUnauthorized()).andReturn();
            assertTrue(wrong.getResponse().getContentAsString(StandardCharsets.UTF_8)
                    .contains("AUTH_FAILED"));
        }
        MvcResult locked = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(username, "Password123")))
                .andExpect(status().isTooManyRequests()).andReturn();
        assertEquals("429", locked.getResponse().getStatus() + "");
        assertNotNull(locked.getResponse().getHeader("Retry-After"));
        assertTrue(locked.getResponse().getContentAsString(StandardCharsets.UTF_8)
                .contains("RATE_LIMITED"));

        Thread.sleep(2200);
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(username, "Password123")))
                .andExpect(status().isOk());
    }

    @Test
    void successfulLoginResetsAccountFailures() throws Exception {
        String username = "reset" + System.nanoTime() % 1_000_000_000L;
        register(username, "Password123");
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(loginBody(username, "WrongPass123")))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(username, "Password123")))
                .andExpect(status().isOk());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(loginBody(username, "WrongPass123")))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(username, "Password123")))
                .andExpect(status().isOk());
    }

    private void register(String username, String password) throws Exception {
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\""
                                + password + "\",\"displayName\":\"Test\"}"))
                .andExpect(status().isCreated());
    }

    private static String loginBody(String username, String password) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
    }
}
