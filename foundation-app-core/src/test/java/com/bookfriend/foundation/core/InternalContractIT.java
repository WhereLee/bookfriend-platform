package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.persistence.UserMapper;
import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.core.internal.InternalHmacFilter;
import com.bookfriend.foundation.wallet.service.WalletService;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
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
class InternalContractIT {

    static final String SECRET = "internal-contract-secret-0123456789";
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
        registry.add("bookfriend.internal.secret", () -> SECRET);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserMapper users;

    @Autowired
    private WalletService wallet;

    @Autowired
    private Clock clock;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void internalContracts() throws Exception {
        String alice = register("alice");
        long aliceId = users.findByUsername("alice").id();
        assertTrue(wallet.issueOrderCredits(aliceId, 7001, 1000, LocalDateTime.now(clock)));

        String reserveBody = "{\"user_id\":" + aliceId + ",\"session_id\":\"sess-1\","
                + "\"client_message_id\":\"m-1\",\"job_type\":\"chat\",\"estimate_credits\":500}";
        String ts = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String reserved = mvc.perform(signedWith(HttpMethod.POST, "/internal/quota/reservations",
                        reserveBody, ts, nonce))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reserved_credits").value(500))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String reservationNo = JsonPath.read(reserved, "$.reservation_no");
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_internal_nonces WHERE nonce = ?", Long.class, nonce));
        assertTrue(jdbc.queryForObject(
                "SELECT expires_at > created_at FROM common_internal_nonces WHERE nonce = ?",
                Boolean.class, nonce));

        mvc.perform(signedWith(HttpMethod.POST, "/internal/quota/reservations", reserveBody, ts, nonce))
                .andExpect(status().isUnauthorized());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_internal_nonces WHERE nonce = ?", Long.class, nonce));
        mvc.perform(signedWith(HttpMethod.POST, "/internal/quota/reservations", reserveBody,
                        Long.toString(Instant.now().getEpochSecond() - 1000), UUID.randomUUID().toString()))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/quota/reservations")
                        .contentType(MediaType.APPLICATION_JSON).content(reserveBody))
                .andExpect(status().isUnauthorized());

        String usageBody = "{\"user_id\":0,\"reservation_no\":\"" + reservationNo
                + "\",\"outcome\":\"success\",\"prompt_tokens\":2000,\"completion_tokens\":1000,"
                + "\"reasoning_tokens\":0,\"cached_tokens\":0,\"cache_miss_tokens\":0,"
                + "\"llm_calls\":1,\"tool_calls\":0,\"web_calls\":0,\"job_type\":\"chat\"}";
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages", usageBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"))
                .andExpect(jsonPath("$.actual_credits").value(4))
                .andExpect(jsonPath("$.charged").value(true));
        assertEquals(996, wallet.account(aliceId).availableCredits());

        String invalidUsage = usageBody.replace("\"prompt_tokens\":2000", "\"prompt_tokens\":-1");
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages", invalidUsage))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        String second = "{\"user_id\":" + aliceId + ",\"session_id\":\"sess-1\","
                + "\"client_message_id\":\"m-2\",\"job_type\":\"chat\",\"estimate_credits\":100}";
        String secondReserved = mvc.perform(signed(HttpMethod.POST, "/internal/quota/reservations", second))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String secondNo = JsonPath.read(secondReserved, "$.reservation_no");
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/reservations/" + secondNo + "/release", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"));
        assertEquals(996, wallet.account(aliceId).availableCredits());

        long bookId = upload(alice);
        String ownerBody = "{\"session_id\":\"sess-9\",\"book_id\":" + bookId
                + ",\"user_id\":" + aliceId + "}";
        mvc.perform(signed(HttpMethod.POST, "/internal/session-owners", ownerBody))
                .andExpect(status().isOk());
        mvc.perform(signed(HttpMethod.GET, "/internal/session-owners/sess-9?probe=1", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owned").value(true))
                .andExpect(jsonPath("$.user_id").value(aliceId))
                .andExpect(jsonPath("$.book_id").value(bookId));

        String ts2 = Long.toString(Instant.now().getEpochSecond());
        String nonce2 = UUID.randomUUID().toString();
        String badSig = HmacSigner.sign(SECRET, "GET", "/internal/session-owners/sess-9", ts2, nonce2,
                new byte[0]);
        mvc.perform(request(HttpMethod.GET, URI.create("/internal/session-owners/sess-9?probe=1"))
                        .header(InternalHmacFilter.TS_HEADER, ts2)
                        .header(InternalHmacFilter.NONCE_HEADER, nonce2)
                        .header(InternalHmacFilter.SIG_HEADER, badSig))
                .andExpect(status().isUnauthorized());

        mvc.perform(signed(HttpMethod.DELETE,
                        "/internal/session-owners/sess-9?user_id=" + aliceId, ""))
                .andExpect(status().isOk());
        mvc.perform(signed(HttpMethod.GET, "/internal/session-owners/sess-9", ""))
                .andExpect(jsonPath("$.owned").value(false));
    }

    private MockHttpServletRequestBuilder signed(HttpMethod method, String pathAndQuery, String body) {
        return signedWith(method, pathAndQuery, body,
                Long.toString(Instant.now().getEpochSecond()), UUID.randomUUID().toString());
    }

    private MockHttpServletRequestBuilder signedWith(HttpMethod method, String pathAndQuery,
                                                     String body, String timestamp, String nonce) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String signature = HmacSigner.sign(SECRET, method.name(), pathAndQuery, timestamp, nonce, bytes);
        return request(method, URI.create(pathAndQuery))
                .header(InternalHmacFilter.TS_HEADER, timestamp)
                .header(InternalHmacFilter.NONCE_HEADER, nonce)
                .header(InternalHmacFilter.SIG_HEADER, signature)
                .contentType(MediaType.APPLICATION_JSON)
                .content(bytes);
    }

    private long upload(String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "book.txt", "text/plain",
                "第一章\n内容".getBytes(StandardCharsets.UTF_8));
        String response = mvc.perform(multipart("/api/catalog/books").file(file)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return ((Number) JsonPath.read(response, "$.id")).longValue();
    }

    private String register(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        String response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }
}
