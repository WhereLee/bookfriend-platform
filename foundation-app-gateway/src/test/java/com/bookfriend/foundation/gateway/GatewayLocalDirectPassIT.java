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
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;





@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class GatewayLocalDirectPassIT {

    static final String JWT_SECRET = "gateway-test-secret-0123456789abcdef";
    static final AtomicReference<String> LAST_SIGNATURE = new AtomicReference<>();
    static final AtomicReference<String> LAST_CONTEXT = new AtomicReference<>();
    static final HttpServer PYTHON;

    static {
        try {
            PYTHON = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
        PYTHON.createContext("/api/harness/ping", exchange -> {
            LAST_SIGNATURE.set(exchange.getRequestHeaders().getFirst("X-Bookfriend-Signature"));
            LAST_CONTEXT.set(exchange.getRequestHeaders().getFirst("X-Bookfriend-Context"));
            respond(exchange, 200, "{\"signed\":" + (LAST_SIGNATURE.get() != null) + "}");
        });
        PYTHON.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("bookfriend.security.jwt-secret", () -> JWT_SECRET);
        registry.add("bookfriend.gateway.context-secret", () -> "");
        registry.add("bookfriend.gateway.python-base-url",
                () -> "http://127.0.0.1:" + PYTHON.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        PYTHON.stop(0);
    }

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void localProfileWithBlankSecretForwardsWithoutSignature() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/harness/ping"))
                .header("Authorization", "Bearer " + jwt("42"))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"signed\":false"));
        assertEquals(null, LAST_SIGNATURE.get(), "local 直通不得携带内部签名");
        assertEquals(null, LAST_CONTEXT.get(), "local 直通不得伪造上下文头");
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
