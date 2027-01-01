package com.bookfriend.gateway.auth;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.support.DbCleanup;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Self-service password reset through the mock email channel, plus device-code slow_down. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class PasswordResetIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String NEW_PASSWORD = "ResetReader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> createdUsers = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
    }

    @Test
    void selfServicePasswordResetThroughMockEmailChannel() throws Exception {
        Session reader = register("reset-self");
        int outboundBefore = count("SELECT COUNT(*) FROM outbound_messages");

        // Unknown accounts get the same generic answer and never receive a message.
        HttpResponse<String> unknown = postJson(
                port, "/api/auth/password/forgot", null, "{\"email\":\"nobody-" + System.nanoTime() + "@x.test\"}");
        assertThat(unknown.statusCode()).isEqualTo(200);
        assertThat(json(unknown.body()).get("message").asText()).contains("如果该邮箱已注册");
        assertThat(count("SELECT COUNT(*) FROM outbound_messages")).isEqualTo(outboundBefore);

        HttpResponse<String> forgot =
                postJson(port, "/api/auth/password/forgot", null, "{\"email\":\"" + reader.email() + "\"}");
        assertThat(forgot.statusCode()).isEqualTo(200);
        assertThat(json(forgot.body()).get("message").asText()).contains("如果该邮箱已注册");
        assertThat(count("SELECT COUNT(*) FROM outbound_messages")).isEqualTo(outboundBefore + 1);

        var outbound = jdbc.queryForMap(
                "SELECT * FROM outbound_messages WHERE recipient = ? ORDER BY id DESC LIMIT 1", reader.email());
        assertThat(outbound.get("channel")).isEqualTo("EMAIL");
        assertThat(outbound.get("template")).isEqualTo("PASSWORD_RESET");
        String code = String.valueOf(outbound.get("code"));
        assertThat(code).matches("[0-9]{6}");
        assertThat(String.valueOf(outbound.get("body"))).contains(code);

        // A second request within the 60s window is throttled silently (same generic message).
        HttpResponse<String> again =
                postJson(port, "/api/auth/password/forgot", null, "{\"email\":\"" + reader.email() + "\"}");
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(count("SELECT COUNT(*) FROM outbound_messages")).isEqualTo(outboundBefore + 1);

        // Wrong code is rejected and counted; weak password is rejected before consuming the code.
        String wrongCode = code.equals("000000") ? "111111" : "000000";
        HttpResponse<String> wrong = reset(reader.email(), wrongCode, NEW_PASSWORD);
        assertThat(wrong.statusCode()).isEqualTo(400);
        assertThat(json(wrong.body()).get("error").get("message").asText()).contains("验证码不正确或已过期");
        assertThat(count(
                        "SELECT attempts FROM password_reset_codes WHERE user_id = ? ORDER BY id DESC LIMIT 1",
                        reader.userId()))
                .isEqualTo(1);
        HttpResponse<String> weak = reset(reader.email(), code, "short");
        assertThat(weak.statusCode()).isEqualTo(400);
        assertThat(json(weak.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");

        // Correct code resets the password and revokes existing sessions.
        HttpResponse<String> ok = reset(reader.email(), code, NEW_PASSWORD);
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(json(ok.body()).get("message").asText()).contains("密码已重置");
        assertThat(postJson(
                                port,
                                "/api/auth/login",
                                null,
                                "{\"email\":\"" + reader.email() + "\",\"password\":\"" + PASSWORD + "\"}")
                        .statusCode())
                .isEqualTo(401);
        assertThat(postJson(
                                port,
                                "/api/auth/login",
                                null,
                                "{\"email\":\"" + reader.email() + "\",\"password\":\"" + NEW_PASSWORD + "\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + reader.refreshToken() + "\"}")
                        .statusCode())
                .isEqualTo(401);

        // The code is single-use.
        HttpResponse<String> reused = reset(reader.email(), code, "Another#Passw0rd");
        assertThat(reused.statusCode()).isEqualTo(400);
        assertThat(json(reused.body()).get("error").get("message").asText()).contains("验证码不正确或已过期");

        // Ops can read the mock outbox (demo aid); readers cannot.
        Session ops = registerOps("reset-ops");
        HttpResponse<String> outbox = get(port, "/api/ops/outbound-messages?limit=10", ops.accessToken(), null);
        assertThat(outbox.statusCode()).isEqualTo(200);
        JsonNode items = json(outbox.body()).get("items");
        assertThat(items.size()).isGreaterThanOrEqualTo(1);
        assertThat(items.get(0).get("template").asText()).isEqualTo("PASSWORD_RESET");
        // P0-2 / OPS-3: the ops outbox view never returns verification codes in clear text.
        assertThat(items.get(0).has("code")).isFalse();
        assertThat(items.get(0).get("recipient").asText()).contains("*");
        assertThat(items.get(0).get("body").asText()).contains("******");
        // The reader's access token was revoked by the password reset itself, so the ops endpoint
        // answers 401 (revoked credential) before any role check; still no access.
        assertThat(get(port, "/api/ops/outbound-messages", reader.accessToken(), null)
                        .statusCode())
                .isIn(401, 403);
    }

    // ---------- helpers ----------

    private HttpResponse<String> reset(String email, String code, String newPassword) throws Exception {
        return postJson(
                port,
                "/api/auth/password/reset",
                null,
                "{\"email\":\"" + email + "\",\"code\":\"" + code + "\",\"newPassword\":\"" + newPassword + "\"}");
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        createdUsers.add(userId);
        return new Session(
                userId,
                body.get("accessToken").asText(),
                body.get("refreshToken").asText(),
                email);
    }

    private Session registerOps(String prefix) throws Exception {
        Session session = register(prefix);
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", session.userId());
        HttpResponse<String> login = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + session.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode body = json(login.body());
        return new Session(
                session.userId(),
                body.get("accessToken").asText(),
                body.get("refreshToken").asText(),
                session.email());
    }

    private record Session(long userId, String accessToken, String refreshToken, String email) {}
}
