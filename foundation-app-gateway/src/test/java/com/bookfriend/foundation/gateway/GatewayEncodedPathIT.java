package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.common.HmacSigner;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;






@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayEncodedPathIT {

    static final String JWT_SECRET = "gateway-test-secret-0123456789abcdef";
    static final String CONTEXT_SECRET = "gateway-context-secret-0123456789";
    static final AtomicInteger PYTHON_HITS = new AtomicInteger();
    static final AtomicBoolean INTERNAL_SIGNATURE_OK = new AtomicBoolean(true);
    static final Map<String, AtomicInteger> CORE_HITS = new ConcurrentHashMap<>();
    static final HttpServer PYTHON;
    static final HttpServer CORE;

    static {
        try {
            PYTHON = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            CORE = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
        PYTHON.createContext("/api/", exchange -> {
            PYTHON_HITS.incrementAndGet();
            respond(exchange, 200, "{\"code\":\"UNEXPECTED_PYTHON_HIT\"}");
        });

        CORE.createContext("/internal/token-version", exchange -> {
            byte[] body = "{\"exists\":true,\"version\":0,\"status\":\"ACTIVE\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        CORE.createContext("/internal/books", exchange -> {
            hit(exchange);
            respond(exchange, 404, "{\"detail\":\"book stub not found\"}");
        });

        CORE.createContext("/internal/session-owners", exchange -> {
            hit(exchange);
            respond(exchange, 200, "{\"owned\":false,\"user_id\":null,\"book_id\":null}");
        });
        PYTHON.start();
        CORE.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("bookfriend.security.jwt-secret", () -> JWT_SECRET);
        registry.add("bookfriend.gateway.context-secret", () -> CONTEXT_SECRET);
        registry.add("bookfriend.gateway.python-base-url",
                () -> "http://127.0.0.1:" + PYTHON.getAddress().getPort());
        registry.add("bookfriend.gateway.commerce-base-url",
                () -> "http://127.0.0.1:" + CORE.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        PYTHON.stop(0);
        CORE.stop(0);
    }

    @BeforeEach
    void reset() {
        CORE_HITS.clear();
        PYTHON_HITS.set(0);
        INTERNAL_SIGNATURE_OK.set(true);
    }

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void encodedBookIdStillTriggersOwnershipCheck() throws Exception {
        String token = jwt("42");
        assertEquals(503, get("/api/harness/books/7/sessions", token).statusCode());
        assertEquals(503, get("/api/harness/books/%37/sessions", token).statusCode());
        assertEquals(2, hits("/internal/books/7"),
                "字面量与编码 bookId 都必须查询 core 归属");
        assertEquals(0, PYTHON_HITS.get(), "归属查询失败不得直通 Python");
        assertTrue(INTERNAL_SIGNATURE_OK.get());
    }

    @Test
    void encodedSessionIdStillTriggersOwnershipCheck() throws Exception {
        String token = jwt("42");
        HttpResponse<String> response = get("/api/harness/sessions/%61bc", token);
        assertEquals(404, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"code\":\"NOT_FOUND\""), response.body());
        assertEquals(1, hits("/internal/session-owners/abc"),
                "编码 sessionId 必须按解码值查询 core");
        assertEquals(0, PYTHON_HITS.get(), "归属校验不通过不得直通 Python");
    }

    @Test
    void encodedNonOwnedBookRouteStillTriggersOwnershipCheck() throws Exception {
        String token = jwt("42");
        assertEquals(503, get("/api/books/%37", token).statusCode());
        assertEquals(1, hits("/internal/books/7"));
        assertEquals(0, PYTHON_HITS.get());
    }

    private static int hits(String path) {
        AtomicInteger count = CORE_HITS.get(path);
        return count == null ? 0 : count.get();
    }

    private static void hit(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        CORE_HITS.computeIfAbsent(exchange.getRequestURI().getPath(),
                key -> new AtomicInteger()).incrementAndGet();
        String target = exchange.getRequestURI().getRawPath()
                + (exchange.getRequestURI().getRawQuery() == null ? ""
                : "?" + exchange.getRequestURI().getRawQuery());
        String timestamp = exchange.getRequestHeaders().getFirst("X-Bookfriend-Timestamp");
        String nonce = exchange.getRequestHeaders().getFirst("X-Bookfriend-Nonce");
        String signature = exchange.getRequestHeaders().getFirst("X-Bookfriend-Signature");
        boolean valid = timestamp != null && nonce != null && signature != null
                && HmacSigner.verify(CONTEXT_SECRET, exchange.getRequestMethod(), target,
                timestamp, nonce, body, signature);
        if (!valid) {
            INTERNAL_SIGNATURE_OK.set(false);
        }
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String jwt(String subject) throws Exception {
        Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
        String header = url.encodeToString(
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = url.encodeToString(
                ("{\"sub\":\"" + subject + "\",\"roles\":[\"USER\"],\"exp\":"
                        + Instant.now().plusSeconds(300).getEpochSecond() + "}")
                        .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + url.encodeToString(
                mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
