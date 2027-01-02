package com.bookfriend.gateway.admin;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.config.CorsConfig;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.support.DbCleanup;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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

/** M4 platform contract: CORS allowlist, security headers/CSP, built-in pages, OpenAPI document. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class OpsPlatformContractIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String ALLOWED_ORIGIN = "http://localhost:5173";
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> userIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
    }

    @Test
    void corsAllowsConfiguredOriginOnlyAndHandlesPreflight() throws Exception {
        HttpResponse<String> preflight = send(HttpRequest.newBuilder()
                .uri(URI.create(base() + "/api/ops/overview"))
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization,content-type")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build());
        assertThat(preflight.statusCode()).isEqualTo(200);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin"))
                .contains(ALLOWED_ORIGIN);
        assertThat(preflight
                        .headers()
                        .firstValue("Access-Control-Allow-Methods")
                        .orElse(""))
                .contains("GET");
        assertThat(preflight
                        .headers()
                        .firstValue("Access-Control-Allow-Headers")
                        .orElse("")
                        .toLowerCase())
                .contains("authorization");
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Credentials"))
                .isEmpty();

        HttpResponse<String> badPreflight = send(HttpRequest.newBuilder()
                .uri(URI.create(base() + "/api/ops/overview"))
                .header("Origin", "http://evil.example")
                .header("Access-Control-Request-Method", "GET")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build());
        assertThat(badPreflight.statusCode()).isEqualTo(403);
        assertThat(badPreflight.headers().firstValue("Access-Control-Allow-Origin"))
                .isEmpty();

        String token = register("cors-reader");
        HttpResponse<String> allowedActual = send(HttpRequest.newBuilder()
                .uri(URI.create(base() + "/api/me"))
                .header("Origin", ALLOWED_ORIGIN)
                .header("Authorization", "Bearer " + token)
                .GET()
                .build());
        assertThat(allowedActual.statusCode()).isEqualTo(200);
        assertThat(allowedActual.headers().firstValue("Access-Control-Allow-Origin"))
                .contains(ALLOWED_ORIGIN);

        HttpResponse<String> blockedActual = send(HttpRequest.newBuilder()
                .uri(URI.create(base() + "/api/me"))
                .header("Origin", "http://evil.example")
                .header("Authorization", "Bearer " + token)
                .GET()
                .build());
        assertThat(blockedActual.statusCode()).isEqualTo(403);
        assertThat(blockedActual.headers().firstValue("Access-Control-Allow-Origin"))
                .isEmpty();
    }

    @Test
    void corsConfigurationRejectsWildcardsAndInvalidOrigins() {
        GatewayProperties wildcard = new GatewayProperties();
        wildcard.getCors().setAllowedOrigins(List.of("*"));
        assertThatThrownBy(() -> new CorsConfig().corsConfigurationSource(wildcard))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("wildcards");

        GatewayProperties withPath = new GatewayProperties();
        withPath.getCors().setAllowedOrigins(List.of("https://app.example.com/sub"));
        assertThatThrownBy(() -> new CorsConfig().corsConfigurationSource(withPath))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("path");

        GatewayProperties ftp = new GatewayProperties();
        ftp.getCors().setAllowedOrigins(List.of("ftp://app.example.com"));
        assertThatThrownBy(() -> new CorsConfig().corsConfigurationSource(ftp))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("http/https");

        GatewayProperties valid = new GatewayProperties();
        valid.getCors().setAllowedOrigins(List.of("https://app.example.com/", "https://app.example.com"));
        assertThat(new CorsConfig().corsConfigurationSource(valid)).isNotNull();
    }

    @Test
    void builtInPagesArePublicWithCspAndStaticAssetsHaveNoInlineScripts() throws Exception {
        for (String path : List.of("/", "/reader")) {
            HttpResponse<String> page = get(port, path, null, null);
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(page.headers().firstValue("Content-Type").orElse("")).contains("text/html");
            assertThat(page.body())
                    .contains("BookFriend 读者页")
                    .contains("/app/reader-core.js")
                    .contains("/app/reader.js")
                    .contains("/app/app.css");
            assertNoInlineScript(page.body());
            assertSecurityHeaders(page);
        }
        HttpResponse<String> ops = get(port, "/ops", null, null);
        assertThat(ops.statusCode()).isEqualTo(200);
        assertThat(ops.body())
                .contains("BookFriend 运营页")
                .contains("/app/ops-core.js")
                .contains("/app/ops-overview.js")
                .contains("/app/ops-gateway.js")
                .contains("/app/ops-finance.js")
                .contains("/app/ops-support.js")
                .contains("/app/ops-accounts.js")
                .contains("/app/ops.js");
        assertNoInlineScript(ops.body());
        assertSecurityHeaders(ops);

        HttpResponse<String> device = get(port, "/device", null, null);
        assertThat(device.statusCode()).isEqualTo(200);
        assertThat(device.body()).contains("BookFriend 设备配对").contains("/app/device.js");
        assertNoInlineScript(device.body());
        assertSecurityHeaders(device);

        HttpResponse<String> js = get(port, "/app/app.js", null, null);
        assertThat(js.statusCode()).isEqualTo(200);
        assertThat(js.headers().firstValue("Content-Type").orElse("")).contains("javascript");
        assertThat(js.body()).contains("use strict").doesNotContain("innerHTML");
        HttpResponse<String> opsJs = get(port, "/app/ops.js", null, null);
        assertThat(opsJs.statusCode()).isEqualTo(200);
        assertThat(opsJs.headers().firstValue("Content-Type").orElse("")).contains("javascript");
        // OPS-13: ops.js is split into module assets; every module is served and the combined
        // source keeps all ticket/support endpoints and has no unsafe DOM/script sinks.
        List<String> opsModules = List.of(
                "/app/ops-core.js",
                "/app/ops-overview.js",
                "/app/ops-gateway.js",
                "/app/ops-finance.js",
                "/app/ops-support.js",
                "/app/ops-accounts.js");
        StringBuilder combined = new StringBuilder(opsJs.body());
        for (String module : opsModules) {
            HttpResponse<String> asset = get(port, module, null, null);
            assertThat(asset.statusCode()).as(module).isEqualTo(200);
            assertThat(asset.headers().firstValue("Content-Type").orElse("")).contains("javascript");
            combined.append(asset.body());
        }
        assertThat(opsJs.body())
                .doesNotContain("innerHTML")
                .doesNotContain("eval(")
                .contains("renderOps");
        assertThat(combined.toString())
                .doesNotContain("innerHTML")
                .doesNotContain("eval(")
                .contains("/api/ops/tickets")
                .contains("/api/ops/outbound-messages")
                .contains("/api/ops/staff")
                .contains("/api/ops/kb/articles")
                .contains("/api/ops/support/metrics")
                .contains("/refund")
                .contains("/attachments/")
                .contains("/assign")
                .contains("/retriage")
                .contains("/evidence")
                .contains("/timeline")
                .contains("ticket-timeline")
                .contains("知识库拦截")
                .contains("助手草稿采用")
                .contains("/assistant")
                .contains("/api/ops/approvals")
                .contains("/reset-password")
                .contains("/api/ops/requests");
        StringBuilder readerJs = new StringBuilder();
        for (String script : List.of(
                "/app/reader-core.js",
                "/app/reader-wallet.js",
                "/app/reader-usage.js",
                "/app/reader-support.js",
                "/app/reader.js")) {
            HttpResponse<String> response = get(port, script, null, null);
            assertThat(response.statusCode()).isEqualTo(200);
            readerJs.append(response.body()).append('\n');
        }
        assertThat(readerJs.toString())
                .doesNotContain("innerHTML")
                .doesNotContain("eval(")
                .contains("/api/me/tickets")
                .contains("/attachments")
                .contains("/api/kb/articles")
                .contains("/satisfaction")
                // OPS-31: CSV exports go through the authenticated download helper and checkout
                // links are scheme-checked with rel=noreferrer.
                .contains("BF.download('/api/usage/requests.csv'")
                .contains("BF.download('/api/wallet/ledger.csv'")
                .contains("function safePayUrl")
                .contains("noopener noreferrer")
                .doesNotContain("href: '/api/usage/requests.csv'")
                .doesNotContain("href: '/api/wallet/ledger.csv'")
                .doesNotContain("href: order.payUrl")
                .contains("/timeline")
                .contains("处理时间线")
                .contains("我的工单");
        HttpResponse<String> css = get(port, "/app/app.css", null, null);
        assertThat(css.statusCode()).isEqualTo(200);
        assertThat(css.headers().firstValue("Content-Type").orElse("")).contains("css");
    }

    @Test
    void openApiDocumentPublishesCompleteContractAndSecuritySchemes() throws Exception {
        // Springdoc builds the document lazily on first request; under a full-suite run that can
        // take longer than the shared 5s helper timeout, so this call gets its own 30s budget.
        HttpResponse<String> response = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + port + "/v3/api-docs"))
                                .timeout(Duration.ofSeconds(30))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode doc = json(response.body());
        assertThat(doc.get("info").get("title").asText()).isEqualTo("BookFriend Gateway API");
        JsonNode paths = doc.get("paths");
        for (String expected : List.of(
                "/api/auth/register",
                "/api/auth/login",
                "/api/auth/refresh",
                "/api/auth/device/start",
                "/api/auth/password/forgot",
                "/api/auth/password/reset",
                "/api/me",
                "/api/service-tokens",
                "/api/wallet",
                "/api/wallet/ledger",
                "/api/usage/requests",
                "/api/notifications",
                "/api/payment/products",
                "/api/payment/orders",
                "/api/ops/overview",
                "/api/ops/channels",
                "/api/ops/channels/{id}",
                "/api/ops/pricing-rules",
                "/api/ops/plans/{id}",
                "/api/ops/credit-packs/{id}",
                "/api/ops/wallet-adjustments",
                "/api/ops/orders/{orderNo}/refunds",
                "/api/ops/reconciliation/runs",
                "/api/ops/reconciliation/items/{id}/resolve",
                "/api/ops/audit-logs",
                "/api/ops/outbound-messages",
                "/api/ops/users/{id}/status",
                "/api/me/tickets",
                "/api/me/tickets/{ticketNo}",
                "/api/me/tickets/{ticketNo}/messages",
                "/api/me/tickets/{ticketNo}/attachments",
                "/api/me/tickets/{ticketNo}/attachments/{attachmentId}",
                "/api/ops/tickets",
                "/api/ops/tickets/{ticketNo}",
                "/api/ops/tickets/{ticketNo}/claim",
                "/api/ops/tickets/{ticketNo}/messages",
                "/api/ops/tickets/{ticketNo}/resolve",
                "/api/ops/tickets/{ticketNo}/close",
                "/api/ops/tickets/{ticketNo}/attachments/{attachmentId}",
                "/api/ops/tickets/{ticketNo}/attachments",
                "/api/ops/tickets/{ticketNo}/refund",
                "/api/ops/tickets/{ticketNo}/assign",
                "/api/ops/tickets/{ticketNo}/auto-assign",
                "/api/ops/tickets/{ticketNo}/release",
                "/api/ops/tickets/{ticketNo}/retriage",
                "/api/ops/tickets/{ticketNo}/evidence",
                "/api/ops/tickets/{ticketNo}/assistant",
                "/api/ops/tickets/{ticketNo}/assistant/runs",
                "/api/ops/tickets/{ticketNo}/timeline",
                "/api/ops/staff",
                "/api/ops/staff/suggest",
                "/api/ops/support/metrics",
                "/api/ops/support/assistant/status",
                "/api/ops/kb/articles",
                "/api/ops/kb/articles/{id}",
                "/api/kb/articles",
                "/api/kb/articles/{id}/feedback",
                "/api/me/tickets/{ticketNo}/satisfaction",
                "/api/me/tickets/{ticketNo}/timeline",
                "/v1/chat/completions",
                "/v1/models",
                "/api/webhooks/payment/virtualpay")) {
            assertThat(paths.has(expected)).as("openapi path " + expected).isTrue();
        }
        // OPS-19: /v1 operations declare both serviceToken and bearerAuth instead of bearer only.
        JsonNode v1Security = paths.get("/v1/chat/completions").get("post").get("security");
        assertThat(v1Security.toString()).contains("serviceToken").contains("bearerAuth");
        JsonNode schemes = doc.get("components").get("securitySchemes");
        assertThat(schemes.get("bearerAuth").get("scheme").asText()).isEqualTo("bearer");
        assertThat(schemes.get("bearerAuth").get("bearerFormat").asText()).isEqualTo("JWT");
        assertThat(schemes.get("serviceToken").get("type").asText()).isEqualTo("apiKey");
        assertThat(schemes.get("serviceToken").get("in").asText()).isEqualTo("header");
        assertThat(schemes.get("serviceToken").get("name").asText()).isEqualTo("Authorization");

        // @AuthenticationPrincipal must not leak into the HTTP contract as a parameter.
        JsonNode listChannels = paths.get("/api/ops/channels").get("get");
        assertThat(listChannels.has("parameters")).isFalse();
        JsonNode createChannel = paths.get("/api/ops/channels").get("post");
        assertThat(createChannel.get("requestBody")).isNotNull();
        JsonNode wallet = paths.get("/api/wallet").get("get");
        assertThat(wallet.has("parameters")).isFalse();
        // Webhook is documented without the global JWT requirement.
        JsonNode webhook = paths.get("/api/webhooks/payment/virtualpay").get("post");
        assertThat(webhook.has("security")).isTrue();
        assertThat(webhook.get("security").size()).isZero();
    }

    private static void assertSecurityHeaders(HttpResponse<String> response) {
        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp)
                .contains("default-src 'self'")
                .contains("script-src 'self'")
                .contains("frame-ancestors 'none'");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(response.headers().firstValue("Referrer-Policy")).contains("strict-origin-when-cross-origin");
        assertThat(response.headers().firstValue("X-Frame-Options")).contains("DENY");
    }

    private static void assertNoInlineScript(String html) {
        assertThat(html).doesNotContain("<script>").doesNotContain("onclick=").doesNotContain("style=");
    }

    private String register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        userIds.add(body.get("user").get("id").asLong());
        return body.get("accessToken").asText();
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
