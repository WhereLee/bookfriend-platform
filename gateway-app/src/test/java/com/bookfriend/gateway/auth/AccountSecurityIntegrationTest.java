package com.bookfriend.gateway.auth;

import static com.bookfriend.gateway.support.WebTestSupport.delete;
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

/** Reader self-service account security: change password, device sessions, OPS reset. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class AccountSecurityIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String NEW_PASSWORD = "NewReader#Passw0rd";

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
    void changePasswordRotatesCurrentSessionAndRevokesOtherDevices() throws Exception {
        Session first = register("acct-pw");
        HttpResponse<String> secondLogin = login(first.email(), PASSWORD);
        assertThat(secondLogin.statusCode()).isEqualTo(200);
        Session second = session(secondLogin);

        HttpResponse<String> sessions = get(port, "/api/me/sessions", first.accessToken(), null);
        assertThat(sessions.statusCode()).isEqualTo(200);
        JsonNode listed = json(sessions.body()).get("sessions");
        assertThat(listed).hasSize(2);
        List<String> families = new ArrayList<>();
        List<String> clientNames = new ArrayList<>();
        listed.forEach(node -> {
            families.add(node.path("familyId").asText());
            clientNames.add(node.path("clientName").asText(""));
        });
        assertThat(families).allMatch(value -> value.length() >= 16);
        assertThat(clientNames).contains("web-browser");

        // Revoking another device's session kills its refresh token immediately.
        String secondFamily = listed.get(0).get("familyId").asText().equals(first.familyId())
                ? listed.get(1).get("familyId").asText()
                : listed.get(0).get("familyId").asText();
        HttpResponse<String> revoked = delete(port, "/api/me/sessions/" + secondFamily, first.accessToken());
        assertThat(revoked.statusCode()).isEqualTo(204);
        HttpResponse<String> revokedAgain = delete(port, "/api/me/sessions/" + secondFamily, first.accessToken());
        assertThat(revokedAgain.statusCode()).isEqualTo(404);

        HttpResponse<String> refreshSecond =
                postJson(port, "/api/auth/refresh", null, refreshBody(second.refreshToken()));
        assertThat(refreshSecond.statusCode()).isEqualTo(401);

        // Wrong current password is rejected with an explicit code.
        HttpResponse<String> wrong = postJson(
                port, "/api/me/password", first.accessToken(), passwordBody("WrongOld#Passw0rd", NEW_PASSWORD));
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(json(wrong.body()).get("error").get("code").asText()).isEqualTo("INVALID_CREDENTIALS");

        HttpResponse<String> tooShort =
                postJson(port, "/api/me/password", first.accessToken(), passwordBody(PASSWORD, "short"));
        assertThat(tooShort.statusCode()).isEqualTo(400);

        HttpResponse<String> changed =
                postJson(port, "/api/me/password", first.accessToken(), passwordBody(PASSWORD, NEW_PASSWORD));
        assertThat(changed.statusCode()).isEqualTo(200);
        JsonNode tokens = json(changed.body());
        String freshAccess = tokens.get("accessToken").asText();
        String freshRefresh = tokens.get("refreshToken").asText();
        assertThat(freshAccess).isNotBlank();
        assertThat(freshRefresh).startsWith("rt_");

        // Old refresh tokens are revoked by the change; the returned family keeps this device in.
        HttpResponse<String> oldRefresh = postJson(port, "/api/auth/refresh", null, refreshBody(first.refreshToken()));
        assertThat(oldRefresh.statusCode()).isEqualTo(401);
        HttpResponse<String> newRefresh = postJson(port, "/api/auth/refresh", null, refreshBody(freshRefresh));
        assertThat(newRefresh.statusCode()).isEqualTo(200);

        // Only the fresh family remains active right after the change (before any new login).
        HttpResponse<String> remaining = get(port, "/api/me/sessions", freshAccess, null);
        JsonNode remainingList = json(remaining.body()).get("sessions");
        assertThat(remainingList).hasSize(1);
        assertThat(remainingList.get(0).get("clientName").asText()).isEqualTo("web-browser");

        HttpResponse<String> oldPassword = login(first.email(), PASSWORD);
        assertThat(oldPassword.statusCode()).isEqualTo(401);
        HttpResponse<String> newPassword = login(first.email(), NEW_PASSWORD);
        assertThat(newPassword.statusCode()).isEqualTo(200);

        Integer audits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action = 'PASSWORD_CHANGED' AND target_id = ?",
                Integer.class,
                String.valueOf(first.userId()));
        assertThat(audits).isGreaterThanOrEqualTo(1);
    }

    @Test
    void opsResetPasswordIssuesTemporaryPasswordAndRevokesAllSessions() throws Exception {
        Session target = register("acct-target");
        Session operator = register("acct-ops");
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", operator.userId());
        HttpResponse<String> opsLogin = login(operator.email(), PASSWORD);
        assertThat(opsLogin.statusCode()).isEqualTo(200);
        assertThat(json(opsLogin.body()).get("user").get("role").asText()).isEqualTo("OPS");
        String opsToken = json(opsLogin.body()).get("accessToken").asText();

        // A reader cannot use the OPS reset endpoint.
        HttpResponse<String> forbidden = postJson(
                port, "/api/ops/users/" + target.userId() + "/reset-password", target.accessToken(), reasonBody());
        assertThat(forbidden.statusCode()).isEqualTo(403);

        HttpResponse<String> reset =
                postJson(port, "/api/ops/users/" + target.userId() + "/reset-password", opsToken, reasonBody());
        assertThat(reset.statusCode()).isEqualTo(200);
        JsonNode body = json(reset.body());
        String temporaryPassword = body.get("temporaryPassword").asText();
        assertThat(temporaryPassword).startsWith("Tmp-").hasSizeGreaterThanOrEqualTo(12);

        HttpResponse<String> oldRefresh = postJson(port, "/api/auth/refresh", null, refreshBody(target.refreshToken()));
        assertThat(oldRefresh.statusCode()).isEqualTo(401);
        assertThat(login(target.email(), PASSWORD).statusCode()).isEqualTo(401);
        assertThat(login(target.email(), temporaryPassword).statusCode()).isEqualTo(200);

        HttpResponse<String> unknown =
                postJson(port, "/api/ops/users/999999999/reset-password", opsToken, reasonBody());
        assertThat(unknown.statusCode()).isEqualTo(404);

        Integer audits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE action = 'PASSWORD_RESET_BY_OPS' AND target_id = ?",
                Integer.class,
                String.valueOf(target.userId()));
        assertThat(audits).isGreaterThanOrEqualTo(1);
    }

    @Test
    void temporaryPasswordMustBeChangedBeforeAccountIsUsableAndExpires() throws Exception {
        Session target = register("tmp-target");
        Session operator = register("tmp-ops");
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", operator.userId());
        String opsToken = json(login(operator.email(), PASSWORD).body())
                .get("accessToken")
                .asText();

        // OPS-6: a reset reason is mandatory.
        assertThat(postJson(port, "/api/ops/users/" + target.userId() + "/reset-password", opsToken, "{}")
                        .statusCode())
                .isEqualTo(400);

        HttpResponse<String> reset =
                postJson(port, "/api/ops/users/" + target.userId() + "/reset-password", opsToken, reasonBody());
        assertThat(reset.statusCode()).isEqualTo(200);
        JsonNode body = json(reset.body());
        String temp = body.get("temporaryPassword").asText();
        assertThat(body.get("expiresAt").isNull()).isFalse();

        HttpResponse<String> loginResponse = login(target.email(), temp);
        assertThat(loginResponse.statusCode()).isEqualTo(200);
        JsonNode session = json(loginResponse.body());
        assertThat(session.get("mustChangePassword").asBoolean()).isTrue();
        String tempToken = session.get("accessToken").asText();

        // AUTH-NEW-3: until the temporary password is replaced only password change / logout /
        // refresh / own profile are reachable.
        HttpResponse<String> blocked = get(port, "/api/me/sessions", tempToken, null);
        assertThat(blocked.statusCode()).isEqualTo(403);
        assertThat(json(blocked.body()).get("error").get("code").asText()).isEqualTo("PASSWORD_CHANGE_REQUIRED");

        HttpResponse<String> changed = postJson(
                port,
                "/api/me/password",
                tempToken,
                "{\"currentPassword\":\"" + temp + "\",\"newPassword\":\"NewPassw0rd!2027\"}");
        assertThat(changed.statusCode()).isEqualTo(200);

        HttpResponse<String> afterLogin = login(target.email(), "NewPassw0rd!2027");
        assertThat(afterLogin.statusCode()).isEqualTo(200);
        JsonNode after = json(afterLogin.body());
        assertThat(after.get("mustChangePassword").asBoolean()).isFalse();
        assertThat(get(port, "/api/me/sessions", after.get("accessToken").asText(), null)
                        .statusCode())
                .isEqualTo(200);

        // The temporary password expires 24h after issue and can no longer be used to log in.
        HttpResponse<String> resetAgain =
                postJson(port, "/api/ops/users/" + target.userId() + "/reset-password", opsToken, reasonBody());
        String temp2 = json(resetAgain.body()).get("temporaryPassword").asText();
        jdbc.update(
                "UPDATE users SET pwd_expires_at = ? WHERE id = ?",
                java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(60)),
                target.userId());
        assertThat(login(target.email(), temp2).statusCode()).isEqualTo(401);
    }

    private static String reasonBody() {
        return "{\"reason\":\"用户申请重置，已通过工单核对身份\"}";
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(port, "/api/auth/register", null, registerBody(email, PASSWORD));
        assertThat(response.statusCode()).isEqualTo(201);
        long userId = json(response.body()).get("user").get("id").asLong();
        createdUsers.add(userId);
        return session(response, userId, email);
    }

    private Session session(HttpResponse<String> response) throws Exception {
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        return session(response, userId, body.get("user").get("email").asText());
    }

    private Session session(HttpResponse<String> response, long userId, String email) throws Exception {
        JsonNode body = json(response.body());
        String accessToken = body.get("accessToken").asText();
        String refreshToken = body.get("refreshToken").asText();
        HttpResponse<String> listed = get(port, "/api/me/sessions", accessToken, null);
        String familyId =
                json(listed.body()).get("sessions").get(0).get("familyId").asText();
        return new Session(userId, email, accessToken, refreshToken, familyId);
    }

    private HttpResponse<String> login(String email, String password) throws Exception {
        return postJson(port, "/api/auth/login", null, registerBody(email, password));
    }

    private static String registerBody(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    private static String refreshBody(String refreshToken) {
        return "{\"refreshToken\":\"" + refreshToken + "\"}";
    }

    private static String passwordBody(String currentPassword, String newPassword) {
        return "{\"currentPassword\":\"" + currentPassword + "\",\"newPassword\":\"" + newPassword + "\"}";
    }

    private record Session(long userId, String email, String accessToken, String refreshToken, String familyId) {}
}
