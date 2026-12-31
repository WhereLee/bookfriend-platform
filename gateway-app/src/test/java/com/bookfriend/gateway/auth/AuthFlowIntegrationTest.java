package com.bookfriend.gateway.auth;

import static com.bookfriend.gateway.support.WebTestSupport.attachAppender;
import static com.bookfriend.gateway.support.WebTestSupport.delete;
import static com.bookfriend.gateway.support.WebTestSupport.detachAppender;
import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bookfriend.gateway.support.DbCleanup;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

/** Real HTTP + MySQL + Redis contract tests for registration, login, JWT, refresh rotation, device codes, service tokens. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class AuthFlowIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> createdUsers = new ArrayList<>();
    private final List<String> createdUserCodes = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
        createdUserCodes.forEach(code -> jdbc.update("DELETE FROM device_codes WHERE user_code = ?", code));
    }

    @Test
    void registerCreatesReaderWithBcryptHashAndEmptyWallet() throws Exception {
        String email = uniqueEmail("Register").toUpperCase();
        HttpResponse<String> response = postJson(port, "/api/auth/register", null, registerBody(email, PASSWORD));
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        String normalizedEmail = email.toLowerCase();
        assertThat(body.get("tokenType").asText()).isEqualTo("Bearer");
        assertThat(body.get("accessToken").asText()).isNotBlank();
        assertThat(body.get("refreshToken").asText()).startsWith("rt_");
        assertThat(body.get("expiresIn").asLong()).isEqualTo(1800L);
        long userId = body.get("user").get("id").asLong();
        createdUsers.add(userId);
        assertThat(body.get("user").get("email").asText()).isEqualTo(normalizedEmail);
        assertThat(body.get("user").get("role").asText()).isEqualTo("READER");

        String storedHash = jdbc.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, userId);
        assertThat(storedHash).startsWith("{bcrypt}$2");
        assertThat(storedHash).doesNotContain(PASSWORD);
        Integer wallets = jdbc.queryForObject("SELECT COUNT(*) FROM wallets WHERE user_id = ?", Integer.class, userId);
        assertThat(wallets).isEqualTo(1);
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM refresh_tokens WHERE user_id = ? AND revoked_at IS NULL", Integer.class, userId);
        assertThat(rows).isEqualTo(1);
        String refreshStored =
                jdbc.queryForObject("SELECT token_hash FROM refresh_tokens WHERE user_id = ?", String.class, userId);
        assertThat(refreshStored)
                .matches("[0-9a-f]{64}")
                .isNotEqualTo(body.get("refreshToken").asText());
    }

    @Test
    void duplicateEmailIsRejectedCaseInsensitively() throws Exception {
        String email = uniqueEmail("dupe");
        HttpResponse<String> first = postJson(port, "/api/auth/register", null, registerBody(email, PASSWORD));
        assertThat(first.statusCode()).isEqualTo(201);
        createdUsers.add(firstUserId(first));

        HttpResponse<String> second =
                postJson(port, "/api/auth/register", null, registerBody(email.toUpperCase(), PASSWORD));
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(json(second.body()).get("error").get("code").asText()).isEqualTo("EMAIL_ALREADY_REGISTERED");
        assertThat(json(second.body()).get("error").get("traceId").asText()).isNotBlank();
    }

    @Test
    void invalidRegistrationInputIsRejected() throws Exception {
        HttpResponse<String> shortPassword = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + uniqueEmail("weak") + "\",\"password\":\"short\"}");
        assertThat(shortPassword.statusCode()).isEqualTo(400);
        assertThat(json(shortPassword.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");

        HttpResponse<String> badEmail = postJson(
                port, "/api/auth/register", null, "{\"email\":\"not-an-email\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(badEmail.statusCode()).isEqualTo(400);
    }

    @Test
    void loginRejectsWrongPasswordAndUnknownEmailWithSameCode() throws Exception {
        String email = uniqueEmail("login");
        HttpResponse<String> registered = postJson(port, "/api/auth/register", null, registerBody(email, PASSWORD));
        createdUsers.add(firstUserId(registered));

        HttpResponse<String> wrong = postJson(
                port, "/api/auth/login", null, "{\"email\":\"" + email + "\",\"password\":\"Wrong#Passw0rd\"}");
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(json(wrong.body()).get("error").get("code").asText()).isEqualTo("INVALID_CREDENTIALS");

        HttpResponse<String> unknown = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + uniqueEmail("ghost") + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(unknown.statusCode()).isEqualTo(401);
        assertThat(json(unknown.body()).get("error").get("code").asText()).isEqualTo("INVALID_CREDENTIALS");

        HttpResponse<String> ok = postJson(
                port, "/api/auth/login", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(json(ok.body()).get("user").get("email").asText()).isEqualTo(email);
    }

    @Test
    void accessTokenWorksOnApiAndMeRequiresAuthentication() throws Exception {
        Session session = register("me");
        HttpResponse<String> me = get(port, "/api/me", session.accessToken(), null);
        assertThat(me.statusCode()).isEqualTo(200);
        JsonNode body = json(me.body());
        assertThat(body.get("id").asLong()).isEqualTo(session.userId());
        assertThat(body.get("role").asText()).isEqualTo("READER");
        assertThat(body.get("tokenType").asText()).isEqualTo("JWT");

        HttpResponse<String> anonymous = get(port, "/api/me", null, "abcdef0123456789abcdef0123456789");
        assertThat(anonymous.statusCode()).isEqualTo(401);
        JsonNode error = json(anonymous.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("TOKEN_INVALID");
        assertThat(error.get("traceId").asText()).isEqualTo("abcdef0123456789abcdef0123456789");
        assertThat(anonymous.headers().firstValue("X-Trace-Id")).contains("abcdef0123456789abcdef0123456789");

        HttpResponse<String> tampered = get(port, "/api/me", session.accessToken() + "x", null);
        assertThat(tampered.statusCode()).isEqualTo(401);
        assertThat(json(tampered.body()).get("error").get("code").asText()).isEqualTo("TOKEN_INVALID");
    }

    @Test
    void refreshRotatesTokenAndReuseRevokesWholeFamily() throws Exception {
        Session session = register("refresh");
        HttpResponse<String> rotated =
                postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + session.refreshToken() + "\"}");
        assertThat(rotated.statusCode()).isEqualTo(200);
        JsonNode rotatedBody = json(rotated.body());
        String newAccess = rotatedBody.get("accessToken").asText();
        String newRefresh = rotatedBody.get("refreshToken").asText();
        assertThat(newRefresh).startsWith("rt_").isNotEqualTo(session.refreshToken());
        assertThat(get(port, "/api/me", newAccess, null).statusCode()).isEqualTo(200);

        HttpResponse<String> reused =
                postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + session.refreshToken() + "\"}");
        assertThat(reused.statusCode()).isEqualTo(401);
        assertThat(json(reused.body()).get("error").get("code").asText()).isEqualTo("TOKEN_REVOKED");

        HttpResponse<String> familyAfterReuse =
                postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + newRefresh + "\"}");
        assertThat(familyAfterReuse.statusCode()).isEqualTo(401);
        assertThat(json(familyAfterReuse.body()).get("error").get("code").asText())
                .isEqualTo("TOKEN_REVOKED");

        Integer active = jdbc.queryForObject(
                "SELECT COUNT(*) FROM refresh_tokens WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class,
                session.userId());
        assertThat(active).isZero();

        HttpResponse<String> garbage =
                postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"rt_does-not-exist\"}");
        assertThat(garbage.statusCode()).isEqualTo(401);
        assertThat(json(garbage.body()).get("error").get("code").asText()).isEqualTo("TOKEN_INVALID");
    }

    @Test
    void serviceTokensAreShownOnceAndWorkOnlyOnV1() throws Exception {
        Session session = register("svc");
        HttpResponse<String> created =
                postJson(port, "/api/service-tokens", session.accessToken(), "{\"name\":\"BookFriend CLI\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode createdBody = json(created.body());
        String rawToken = createdBody.get("token").asText();
        long tokenId = createdBody.get("id").asLong();
        assertThat(rawToken).matches("sk-bf-[A-Za-z0-9_-]{43}");
        assertThat(createdBody.get("prefix").asText()).isEqualTo(rawToken.substring(0, 12));

        HttpResponse<String> list = get(port, "/api/service-tokens", session.accessToken(), null);
        assertThat(list.statusCode()).isEqualTo(200);
        JsonNode tokens = json(list.body()).get("tokens");
        assertThat(tokens.size()).isEqualTo(1);
        assertThat(tokens.get(0).get("prefix").asText()).isEqualTo(rawToken.substring(0, 12));
        assertThat(list.body()).doesNotContain(rawToken);
        assertThat(json(list.body()).toString()).doesNotContain("tokenHash", "token_hash");

        String storedHash =
                jdbc.queryForObject("SELECT token_hash FROM service_tokens WHERE id = ?", String.class, tokenId);
        assertThat(storedHash).matches("[0-9a-f]{64}");

        HttpResponse<String> onModels = get(port, "/v1/models", rawToken, null);
        assertThat(onModels.statusCode()).isEqualTo(200);
        HttpResponse<String> onApi = get(port, "/api/me", rawToken, null);
        assertThat(onApi.statusCode()).isEqualTo(401);
        assertThat(json(onApi.body()).get("error").get("code").asText()).isEqualTo("TOKEN_INVALID");

        HttpResponse<String> revoked = delete(port, "/api/service-tokens/" + tokenId, session.accessToken());
        assertThat(revoked.statusCode()).isEqualTo(204);
        HttpResponse<String> afterRevoke = get(port, "/v1/models", rawToken, null);
        assertThat(afterRevoke.statusCode()).isEqualTo(401);
        JsonNode error = json(afterRevoke.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("TOKEN_REVOKED");
        assertThat(error.get("type").asText()).isEqualTo("authentication_error");
        assertThat(error.has("param")).isTrue();
        assertThat(error.get("param").isNull()).isTrue();

        Session other = register("svc-other");
        HttpResponse<String> foreignRevoke = delete(port, "/api/service-tokens/" + tokenId, other.accessToken());
        assertThat(foreignRevoke.statusCode()).isEqualTo(404);
    }

    @Test
    void logoutRevokesRefreshFamilyIdempotently() throws Exception {
        Session session = register("logout");
        HttpResponse<String> logout =
                postJson(port, "/api/auth/logout", null, "{\"refreshToken\":\"" + session.refreshToken() + "\"}");
        assertThat(logout.statusCode()).isEqualTo(204);
        HttpResponse<String> afterLogout =
                postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + session.refreshToken() + "\"}");
        assertThat(afterLogout.statusCode()).isEqualTo(401);
        assertThat(json(afterLogout.body()).get("error").get("code").asText()).isEqualTo("TOKEN_REVOKED");

        HttpResponse<String> again =
                postJson(port, "/api/auth/logout", null, "{\"refreshToken\":\"rt_unknown-token-value\"}");
        assertThat(again.statusCode()).isEqualTo(204);
    }

    @Test
    void deviceCodeFlowPendingApproveExchangeOnce() throws Exception {
        Session session = register("device");
        HttpResponse<String> started =
                postJson(port, "/api/auth/device/start", null, "{\"clientName\":\"BookFriend Desktop\"}");
        assertThat(started.statusCode()).isEqualTo(200);
        JsonNode startBody = json(started.body());
        String deviceCode = startBody.get("deviceCode").asText();
        String userCode = startBody.get("userCode").asText();
        createdUserCodes.add(userCode.replace("-", ""));
        assertThat(deviceCode).matches("dc_[A-Za-z0-9_-]{43}");
        assertThat(userCode).matches("[A-Z2-9]{4}-[A-Z2-9]{4}");
        assertThat(startBody.get("intervalS").asInt()).isEqualTo(5);
        assertThat(startBody.get("expiresInS").asLong()).isEqualTo(600L);
        assertThat(startBody.get("verificationUri").asText()).startsWith("http://127.0.0.1:8080/");

        HttpResponse<String> pending =
                postJson(port, "/api/auth/device/token", null, "{\"deviceCode\":\"" + deviceCode + "\"}");
        assertThat(pending.statusCode()).isEqualTo(428);
        assertThat(json(pending.body()).get("error").get("code").asText()).isEqualTo("AUTHORIZATION_PENDING");

        // Polling faster than the advertised interval while pending is answered with slow_down
        // (RFC 8628) instead of another AUTHORIZATION_PENDING.
        HttpResponse<String> tooFast =
                postJson(port, "/api/auth/device/token", null, "{\"deviceCode\":\"" + deviceCode + "\"}");
        assertThat(tooFast.statusCode()).isEqualTo(429);
        assertThat(json(tooFast.body()).get("error").get("message").asText()).contains("slow_down");

        String sloppyCode = userCode.toLowerCase().replace("-", " ");
        HttpResponse<String> approved = postJson(
                port, "/api/auth/device/approve", session.accessToken(), "{\"userCode\":\"" + sloppyCode + "\"}");
        assertThat(approved.statusCode()).isEqualTo(200);
        assertThat(json(approved.body()).get("status").asText()).isEqualTo("APPROVED");

        HttpResponse<String> approvedAgain = postJson(
                port, "/api/auth/device/approve", session.accessToken(), "{\"userCode\":\"" + userCode + "\"}");
        assertThat(approvedAgain.statusCode()).isEqualTo(400);
        assertThat(json(approvedAgain.body()).get("error").get("code").asText()).isEqualTo("DEVICE_CODE_INVALID");

        HttpResponse<String> exchanged =
                postJson(port, "/api/auth/device/token", null, "{\"deviceCode\":\"" + deviceCode + "\"}");
        assertThat(exchanged.statusCode()).isEqualTo(200);
        JsonNode exchangedBody = json(exchanged.body());
        assertThat(exchangedBody.get("accessToken").asText()).isNotBlank();
        assertThat(exchangedBody.get("refreshToken").asText()).startsWith("rt_");
        assertThat(exchangedBody.get("user").get("id").asLong()).isEqualTo(session.userId());
        assertThat(get(port, "/api/me", exchangedBody.get("accessToken").asText(), null)
                        .statusCode())
                .isEqualTo(200);

        HttpResponse<String> replay =
                postJson(port, "/api/auth/device/token", null, "{\"deviceCode\":\"" + deviceCode + "\"}");
        assertThat(replay.statusCode()).isEqualTo(400);
        assertThat(json(replay.body()).get("error").get("code").asText()).isEqualTo("DEVICE_CODE_INVALID");

        HttpResponse<String> unknown =
                postJson(port, "/api/auth/device/token", null, "{\"deviceCode\":\"dc_unknown-device-code\"}");
        assertThat(unknown.statusCode()).isEqualTo(400);
    }

    @Test
    void expiredDeviceCodeCannotBeApprovedOrExchanged() throws Exception {
        Session session = register("device-exp");
        HttpResponse<String> started =
                postJson(port, "/api/auth/device/start", null, "{\"clientName\":\"BookFriend Desktop\"}");
        JsonNode startBody = json(started.body());
        String deviceCode = startBody.get("deviceCode").asText();
        String storedCode = startBody.get("userCode").asText().replace("-", "");
        createdUserCodes.add(storedCode);
        jdbc.update(
                "UPDATE device_codes SET expires_at = ? WHERE user_code = ?",
                java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(5)),
                storedCode);

        HttpResponse<String> pollExpired =
                postJson(port, "/api/auth/device/token", null, "{\"deviceCode\":\"" + deviceCode + "\"}");
        assertThat(pollExpired.statusCode()).isEqualTo(400);
        assertThat(json(pollExpired.body()).get("error").get("code").asText()).isEqualTo("DEVICE_CODE_EXPIRED");

        HttpResponse<String> approveExpired = postJson(
                port, "/api/auth/device/approve", session.accessToken(), "{\"userCode\":\"" + storedCode + "\"}");
        assertThat(approveExpired.statusCode()).isEqualTo(400);
        assertThat(json(approveExpired.body()).get("error").get("code").asText())
                .isEqualTo("DEVICE_CODE_EXPIRED");

        HttpResponse<String> unknownApprove =
                postJson(port, "/api/auth/device/approve", session.accessToken(), "{\"userCode\":\"ZZZZ-ZZZZ\"}");
        assertThat(unknownApprove.statusCode()).isEqualTo(400);
        assertThat(json(unknownApprove.body()).get("error").get("code").asText())
                .isEqualTo("DEVICE_CODE_INVALID");
    }

    @Test
    void authLogsUseStructuredEventsWithoutSecrets() throws Exception {
        String authLogger = "com.bookfriend.gateway.auth.service.AuthService";
        String refreshLogger = "com.bookfriend.gateway.auth.service.RefreshTokenService";
        ListAppender<ILoggingEvent> authAppender = attachAppender(authLogger);
        ListAppender<ILoggingEvent> refreshAppender = attachAppender(refreshLogger);
        try {
            Session session = register("logs");
            postJson(
                    port,
                    "/api/auth/login",
                    null,
                    "{\"email\":\"" + session.email() + "\",\"password\":\"" + PASSWORD + "\"}");
            postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + session.refreshToken() + "\"}");
            postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + session.refreshToken() + "\"}");

            LoggerContext context = (LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
            net.logstash.logback.encoder.LogstashEncoder encoder = new net.logstash.logback.encoder.LogstashEncoder();
            encoder.setContext(context);
            encoder.setCustomFields("{\"service\":\"gateway-app\"}");
            encoder.start();
            try {
                String loginJson = authAppender.list.stream()
                        .filter(e -> "user login succeeded".equals(e.getFormattedMessage()))
                        .map(e -> encode(encoder, e))
                        .findFirst()
                        .orElseThrow();
                JsonNode login = json(loginJson);
                assertThat(login.get("event").asText()).isEqualTo("user_login_succeeded");
                assertThat(login.get("outcome").asText()).isEqualTo("ok");
                assertThat(login.get("userId").asLong()).isEqualTo(session.userId());
                assertThat(login.get("email").asText()).contains("***@").doesNotContain(session.email());
                assertThat(loginJson).doesNotContain(PASSWORD);

                String reuseJson = refreshAppender.list.stream()
                        .filter(e -> "refresh token reuse detected; family revoked".equals(e.getFormattedMessage()))
                        .map(e -> encode(encoder, e))
                        .findFirst()
                        .orElseThrow();
                JsonNode reuse = json(reuseJson);
                assertThat(reuse.get("event").asText()).isEqualTo("token_reuse_detected");
                assertThat(reuse.get("outcome").asText()).isEqualTo("rejected");
                assertThat(reuse.get("userId").asLong()).isEqualTo(session.userId());
                assertThat(reuseJson).doesNotContain(session.refreshToken()).doesNotContain("rt_");
            } finally {
                encoder.stop();
            }
        } finally {
            detachAppender(authLogger, authAppender);
            detachAppender(refreshLogger, refreshAppender);
        }
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(port, "/api/auth/register", null, registerBody(email, PASSWORD));
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        createdUsers.add(userId);
        return new Session(
                userId,
                email,
                body.get("accessToken").asText(),
                body.get("refreshToken").asText());
    }

    private static String registerBody(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    private static long firstUserId(HttpResponse<String> response) throws Exception {
        return json(response.body()).get("user").get("id").asLong();
    }

    private static String encode(net.logstash.logback.encoder.LogstashEncoder encoder, ILoggingEvent event) {
        return new String(encoder.encode(event), StandardCharsets.UTF_8);
    }

    private record Session(long userId, String email, String accessToken, String refreshToken) {}
}
