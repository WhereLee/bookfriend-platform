package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;





@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayPythonForwardBlockedIT {

    static final String JWT_SECRET = "gateway-test-secret-0123456789abcdef";
    static final AtomicInteger PYTHON_HITS = new AtomicInteger();
    static final HttpServer PYTHON;
    static final HttpServer COMMERCE;

    static {
        try {
            PYTHON = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            COMMERCE = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
        PYTHON.createContext("/api/", exchange -> {
            PYTHON_HITS.incrementAndGet();
            respond(exchange, 200, "{\"code\":\"UNEXPECTED_UPSTREAM\"}");
        });
        COMMERCE.createContext("/internal/token-version", exchange -> respond(exchange, 200,
                "{\"exists\":true,\"version\":0,\"status\":\"ACTIVE\"}"));
        COMMERCE.createContext("/api/orders", exchange -> respond(exchange, 200,
                "{\"path\":\"" + exchange.getRequestURI().getPath() + "\",\"idempotency\":\""
                        + exchange.getRequestHeaders().getFirst("Idempotency-Key") + "\"}"));
        COMMERCE.createContext("/api/auth/login", exchange -> respond(exchange, 200,
                "{\"accessToken\":\"stub-token\"}"));
        PYTHON.start();
        COMMERCE.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("bookfriend.security.jwt-secret", () -> JWT_SECRET);

        registry.add("bookfriend.gateway.context-secret", () -> "");
        registry.add("bookfriend.gateway.python-base-url",
                () -> "http://127.0.0.1:" + PYTHON.getAddress().getPort());
        registry.add("bookfriend.gateway.commerce-base-url",
                () -> "http://127.0.0.1:" + COMMERCE.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        PYTHON.stop(0);
        COMMERCE.stop(0);
    }

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void pythonForwardsAreBlockedWith503AndUnifiedErrorBody() throws Exception {
        String token = jwt("42");
        int before = PYTHON_HITS.get();

        assertBlocked(get("/api/harness/ping", token));
        assertBlocked(get("/api/harness/sessions/s1/events", token));
        assertBlocked(get("/api/sessions/s1/journal", token));
        assertBlocked(get("/api/books/7/pages", token));
        assertBlocked(send(HttpRequest.newBuilder(uri("/api/harness/books/7/sessions"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build()));
        assertBlocked(send(HttpRequest.newBuilder(uri("/api/harness/sessions/new1"))
                .header("Authorization", "Bearer " + token)
                .DELETE()
                .build()));

        assertEquals(before, PYTHON_HITS.get(), "Python 不得收到任何无签名转发");
    }

    @Test
    void anonymousAuthWorksAndAuthenticatedCommerceFailsClosedWithoutSecret() throws Exception {
        String token = jwt("42");
        HttpRequest order = HttpRequest.newBuilder(uri("/commerce/orders"))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "g0j-key-1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"productId\":1,\"quantity\":1}"))
                .build();
        HttpResponse<String> orders = send(order);
        assertEquals(503, orders.statusCode());
        assertTrue(orders.body().contains("token_version_unavailable"), orders.body());

        HttpRequest login = HttpRequest.newBuilder(uri("/api/auth/login"))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> loginResponse = send(login);
        assertEquals(200, loginResponse.statusCode());
        assertTrue(loginResponse.body().contains("stub-token"));
    }

    private static void assertBlocked(HttpResponse<String> response) {
        assertEquals(503, response.statusCode());
        assertTrue(response.body().contains("\"code\":\"UNAVAILABLE\""), response.body());
        assertTrue(response.body().contains("local profile"), response.body());
        assertTrue(response.body().contains("\"request_id\""), response.body());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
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

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
