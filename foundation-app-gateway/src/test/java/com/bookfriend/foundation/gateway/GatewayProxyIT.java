package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.testsupport.MuxStubServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayProxyIT {

    static final String JWT_SECRET = "gateway-test-secret-0123456789abcdef";
    static final String CONTEXT_SECRET = "gateway-context-secret-0123456789";
    static final AtomicInteger BANNED_HITS = new AtomicInteger();
    static final AtomicInteger PYTHON_SESSION_HITS = new AtomicInteger();
    static final AtomicReference<String> REGISTERED_BODY = new AtomicReference<>();
    static final AtomicReference<String> DELETED_TARGET = new AtomicReference<>();
    static final AtomicBoolean INTERNAL_SIGNATURE_OK = new AtomicBoolean(true);
    static final AtomicBoolean S1_OWNED = new AtomicBoolean(true);
    static final AtomicBoolean REGISTER_FAILS = new AtomicBoolean(false);
    static final AtomicInteger PYTHON_SESSION_DELETES = new AtomicInteger();
    static final AtomicReference<Map<String, List<String>>> WS_HANDSHAKE_HEADERS = new AtomicReference<>();
    static final HttpServer PYTHON;
    static final HttpServer COMMERCE;
    static final ConfigurableApplicationContext WS_STUB;
    static final int WS_PORT;

    static {
        System.setProperty("jdk.httpclient.allowRestrictedHeaders", "upgrade");
        try {
            PYTHON = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            COMMERCE = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
        PYTHON.createContext("/api/harness/ping", exchange -> {
            String body = "{\"auth\":\"" + exchange.getRequestHeaders().getFirst("Authorization")
                    + "\",\"hasContext\":" + (exchange.getRequestHeaders().getFirst("X-Bookfriend-Context") != null)
                    + ",\"hasContextSig\":"
                    + (exchange.getRequestHeaders().getFirst("X-Bookfriend-Context-Signature") != null)
                    + ",\"query\":\"" + exchange.getRequestURI().getRawQuery()
                    + "\",\"signed\":" + verifyIncoming(exchange) + "}";
            respond(exchange, 200, body);
        });
        PYTHON.createContext("/api/encoded", exchange ->
                respond(exchange, 200, "{\"signed\":" + verifyIncoming(exchange) + "}"));
        PYTHON.createContext("/api/boom", exchange -> {
            if (!verified(exchange)) {
                return;
            }
            respond(exchange, 500, "{\"detail\":\"python exploded\"}");
        });
        PYTHON.createContext("/api/missing", exchange -> {
            if (!verified(exchange)) {
                return;
            }
            respond(exchange, 404, "{\"detail\":\"not here\"}");
        });
        PYTHON.createContext("/api/books", exchange -> {
            BANNED_HITS.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        PYTHON.createContext("/api/harness/books/7/sessions", exchange -> {
            if (!verified(exchange)) {
                return;
            }
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 200, "{\"id\":\"new1\",\"bookId\":\"7\"}");
            } else {
                respond(exchange, 200, "[]");
            }
        });
        PYTHON.createContext("/api/harness/sessions/s1/events", exchange -> {
            if (!verifyIncoming(exchange)) {
                respond(exchange, 401, "{\"detail\":\"bad signature\"}");
                return;
            }
            PYTHON_SESSION_HITS.incrementAndGet();
            respond(exchange, 200, "{\"path\":\"" + exchange.getRequestURI().getPath() + "\"}");
        });
        PYTHON.createContext("/api/harness/sessions/new1", exchange -> {
            if (!verifyIncoming(exchange)) {
                respond(exchange, 401, "{\"detail\":\"bad signature\"}");
                return;
            }
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                PYTHON_SESSION_DELETES.incrementAndGet();
            }
            respond(exchange, 200, "{\"deleted\":true,\"sessionId\":\"new1\"}");
        });
        PYTHON.createContext("/api/sessions/s1/journal", exchange -> {
            if (!verifyIncoming(exchange)) {
                respond(exchange, 401, "{\"detail\":\"bad signature\"}");
                return;
            }
            respond(exchange, 200, "{\"journal\":[]}");
        });
        PYTHON.createContext("/api/books/7/pages", exchange -> {
            if (!verifyIncoming(exchange)) {
                respond(exchange, 401, "{\"detail\":\"bad signature\"}");
                return;
            }
            respond(exchange, 200, "{\"pages\":1}");
        });
        COMMERCE.createContext("/api/auth/login", exchange ->
                respond(exchange, 200, "{\"accessToken\":\"stub-token\"}"));
        COMMERCE.createContext("/api/orders", exchange ->
                respond(exchange, 200, "{\"path\":\"" + exchange.getRequestURI().getPath()
                        + "\",\"idempotency\":\""
                        + exchange.getRequestHeaders().getFirst("Idempotency-Key") + "\"}"));
        COMMERCE.createContext("/internal/session-owners", GatewayProxyIT::internalSessionOwners);
        COMMERCE.createContext("/internal/books", GatewayProxyIT::internalBooks);
        COMMERCE.createContext("/internal/token-version", exchange -> respond(exchange, 200,
                "{\"exists\":true,\"version\":0,\"status\":\"ACTIVE\"}"));
        PYTHON.start();
        COMMERCE.start();
        WS_STUB = MuxStubServer.start(WS_HANDSHAKE_HEADERS, CONTEXT_SECRET);
        WS_PORT = MuxStubServer.port(WS_STUB);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("bookfriend.security.jwt-secret", () -> JWT_SECRET);
        registry.add("bookfriend.gateway.context-secret", () -> CONTEXT_SECRET);
        registry.add("bookfriend.gateway.python-base-url",
                () -> "http://127.0.0.1:" + PYTHON.getAddress().getPort());
        registry.add("bookfriend.gateway.python-ws-base-url",
                () -> "http://127.0.0.1:" + WS_PORT);
        registry.add("bookfriend.gateway.commerce-base-url",
                () -> "http://127.0.0.1:" + COMMERCE.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        PYTHON.stop(0);
        COMMERCE.stop(0);
        try {
            WS_STUB.close();
        } catch (Exception ignored) {
        }
    }

    @org.junit.jupiter.api.BeforeEach
    void resetState() {
        S1_OWNED.set(true);
        REGISTER_FAILS.set(false);
        REGISTERED_BODY.set(null);
        DELETED_TARGET.set(null);
        PYTHON_SESSION_DELETES.set(0);
    }

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void enforcesTokenVersionAndForcedPasswordChange() throws Exception {
        HttpResponse<String> revoked = get("/api/harness/ping", jwtWith("42", "\"ver\":1"));
        assertEquals(401, revoked.statusCode(), revoked.body());
        assertTrue(revoked.body().contains("token_version_revoked"), revoked.body());

        HttpResponse<String> mustChange = get("/api/harness/ping",
                jwtWith("42", "\"ver\":0,\"must_change_password\":true"));
        assertEquals(403, mustChange.statusCode(), mustChange.body());
        assertTrue(mustChange.body().contains("PASSWORD_CHANGE_REQUIRED"), mustChange.body());
    }

    @Test
    void gatewayContracts() throws Exception {
        HttpResponse<String> anonymous = get("/api/harness/ping", null);
        assertEquals(401, anonymous.statusCode());
        assertTrue(anonymous.body().contains("\"code\":\"UNAUTHORIZED\""));

        String token = jwt("42");
        HttpResponse<String> proxied = get("/api/harness/ping", token);
        assertEquals(200, proxied.statusCode());
        assertTrue(proxied.body().contains("Bearer " + token));
        assertTrue(proxied.body().contains("\"hasContext\":true"));
        assertTrue(proxied.body().contains("\"hasContextSig\":true"));
        assertTrue(proxied.body().contains("\"signed\":true"));

        HttpResponse<String> withQuery = get("/api/harness/ping?probe=1&b=2", token);
        assertEquals(200, withQuery.statusCode());
        assertTrue(withQuery.body().contains("\"query\":\"probe=1&b=2\""));
        assertTrue(withQuery.body().contains("\"signed\":true"));


        HttpResponse<String> encoded = get("/api/%65ncoded?q=1", token);
        assertEquals(200, encoded.statusCode());
        assertTrue(encoded.body().contains("\"signed\":true"));

        HttpResponse<String> boom = get("/api/boom", token);
        assertEquals(500, boom.statusCode());
        assertTrue(boom.body().contains("\"code\":\"INTERNAL\""));
        assertTrue(boom.body().contains("python exploded"));

        HttpResponse<String> missing = get("/api/missing", token);
        assertEquals(404, missing.statusCode());
        assertTrue(missing.body().contains("\"code\":\"NOT_FOUND\""));

        HttpRequest banned = HttpRequest.newBuilder(uri("/api/books"))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> bannedResponse = client.send(banned, HttpResponse.BodyHandlers.ofString());
        assertEquals(410, bannedResponse.statusCode());
        assertTrue(bannedResponse.body().contains("USE_COMMERCE_UPLOAD"));
        assertEquals(0, BANNED_HITS.get());

        HttpRequest orderRequest = HttpRequest.newBuilder(uri("/commerce/orders"))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "order-key-1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"productId\":1,\"quantity\":1}"))
                .build();
        HttpResponse<String> orders = client.send(orderRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, orders.statusCode());
        assertTrue(orders.body().contains("/api/orders"));
        assertTrue(orders.body().contains("\"idempotency\":\"order-key-1\""));

        HttpRequest login = HttpRequest.newBuilder(uri("/api/auth/login"))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> loginResponse = client.send(login, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, loginResponse.statusCode());
        assertTrue(loginResponse.body().contains("stub-token"));
    }

    @Test
    void ownershipGuardsAndSessionLinkage() throws Exception {
        String owner = jwt("42");
        String stranger = jwt("99");

        assertEquals(200, get("/api/harness/sessions/s1/events", owner).statusCode());
        assertEquals(404, get("/api/harness/sessions/s1/events", stranger).statusCode());
        assertEquals(200, get("/api/books/7/pages", owner).statusCode());
        assertEquals(404, get("/api/books/7/pages", stranger).statusCode());
        assertEquals(200, get("/api/sessions/s1/journal", owner).statusCode());
        assertEquals(404, get("/api/sessions/s1/journal", stranger).statusCode());
        assertEquals(404, get("/api/harness/books/8/sessions", owner).statusCode());

        REGISTERED_BODY.set(null);
        HttpRequest create = HttpRequest.newBuilder(uri("/api/harness/books/7/sessions"))
                .header("Authorization", "Bearer " + owner)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"t\"}"))
                .build();
        HttpResponse<String> created = client.send(create, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, created.statusCode());
        assertEquals("{\"id\":\"new1\",\"bookId\":\"7\"}", created.body());
        assertNotNull(REGISTERED_BODY.get());
        assertTrue(REGISTERED_BODY.get().contains("\"session_id\":\"new1\""));
        assertTrue(REGISTERED_BODY.get().contains("\"book_id\":7"));
        assertTrue(REGISTERED_BODY.get().contains("\"user_id\":42"));
        assertTrue(INTERNAL_SIGNATURE_OK.get());

        HttpRequest createForbidden = HttpRequest.newBuilder(uri("/api/harness/books/8/sessions"))
                .header("Authorization", "Bearer " + owner)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        assertEquals(404, client.send(createForbidden,
                HttpResponse.BodyHandlers.ofString()).statusCode());

        DELETED_TARGET.set(null);
        HttpRequest delete = HttpRequest.newBuilder(uri("/api/harness/sessions/new1"))
                .header("Authorization", "Bearer " + owner)
                .DELETE()
                .build();
        assertEquals(200, client.send(delete, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertNotNull(DELETED_TARGET.get());
        assertTrue(DELETED_TARGET.get().contains("user_id=42"));

        REGISTER_FAILS.set(true);
        HttpRequest createRollback = HttpRequest.newBuilder(uri("/api/harness/books/7/sessions"))
                .header("Authorization", "Bearer " + owner)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        assertEquals(503, client.send(createRollback,
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertTrue(PYTHON_SESSION_DELETES.get() >= 1);

        HttpRequest bannedSlash = HttpRequest.newBuilder(uri("/api/books/7/replace/"))
                .header("Authorization", "Bearer " + owner)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        assertEquals(410, client.send(bannedSlash,
                HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void muxTunnel() throws Exception {
        String owner = jwt("42");
        String ticket = issueTicket(owner, "s1");
        assertEquals(401, statusOfFailedHandshake("ws://127.0.0.1:" + port
                + "/api/remote.mux?ticket=missing"));

        QueueListener listener = new QueueListener();
        WebSocket socket = connect("/api/remote.mux?ticket=" + ticket, listener);
        socket.sendText("{\"type\":\"open\",\"streamId\":\"st1\",\"sessionId\":\"s1\"}", true)
                .get(5, TimeUnit.SECONDS);
        String echoed = listener.messages.poll(5, TimeUnit.SECONDS);
        assertNotNull(echoed);
        assertTrue(echoed.contains("\"type\":\"end\""));
        assertTrue(echoed.contains("\"streamId\":\"st1\""));

        Map<String, List<String>> handshake = WS_HANDSHAKE_HEADERS.get();
        assertNotNull(handshake);
        String timestamp = first(handshake, "X-Bookfriend-Timestamp");
        String nonce = first(handshake, "X-Bookfriend-Nonce");
        String signature = first(handshake, "X-Bookfriend-Signature");
        assertNotNull(timestamp);
        assertNotNull(nonce);
        assertTrue(HmacSigner.verify(CONTEXT_SECRET, "GET", "/api/remote.mux",
                timestamp, nonce, new byte[0], signature));
        String context = first(handshake, "X-Bookfriend-Context");
        String contextSignature = first(handshake, "X-Bookfriend-Context-Signature");
        assertNotNull(context);
        assertNotNull(contextSignature);
        assertTrue(contextSignature.equals(HmacSigner.hmacHex(CONTEXT_SECRET,
                context.getBytes(StandardCharsets.UTF_8))));
        String contextPayload = new String(Base64.getUrlDecoder().decode(context),
                StandardCharsets.UTF_8);
        assertTrue(contextPayload.contains("\"sub\":\"42\""));
        long exp = Long.parseLong(contextPayload.replaceAll(".*\"exp\":(\\d+).*", "$1"));
        assertTrue(exp - Instant.now().getEpochSecond() <= 61);

        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);

        String revokedTicket = issueTicket(owner, "s1");
        QueueListener revokedListener = new QueueListener();
        WebSocket revoked = connect("/api/remote.mux?ticket=" + revokedTicket, revokedListener);
        S1_OWNED.set(false);
        revoked.sendText("{\"type\":\"open\",\"streamId\":\"st1\",\"sessionId\":\"s1\"}", true)
                .get(5, TimeUnit.SECONDS);
        assertEquals(1008, revokedListener.closeCode.poll(5, TimeUnit.SECONDS));
        S1_OWNED.set(true);

        assertEquals(401, statusOfFailedHandshake("ws://127.0.0.1:" + port
                + "/api/remote.mux?ticket=" + ticket));

        assertTrue(issueTicketStatus(jwt("99"), "s1") == 404);
        String wrongSessionTicket = issueTicket(owner, "s1");
        QueueListener wrongListener = new QueueListener();
        WebSocket wrong = connect("/api/remote.mux?ticket=" + wrongSessionTicket, wrongListener);
        wrong.sendText("{\"type\":\"open\",\"streamId\":\"st1\",\"sessionId\":\"s2\"}", true)
                .get(5, TimeUnit.SECONDS);
        assertEquals(1008, wrongListener.closeCode.poll(5, TimeUnit.SECONDS));
    }

    private String issueTicket(String token, String sessionId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/ws-tickets"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"session_id\":\"" + sessionId + "\"}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        int start = response.body().indexOf("\"ticket\":\"") + "\"ticket\":\"".length();
        return response.body().substring(start, response.body().indexOf('"', start));
    }

    private int issueTicketStatus(String token, String sessionId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/ws-tickets"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"session_id\":\"" + sessionId + "\"}"))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private WebSocket connect(String path, QueueListener listener) {
        return client.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener)
                .join();
    }

    private int statusOfFailedHandshake(String wsUrl) {
        try {
            client.newWebSocketBuilder().buildAsync(URI.create(wsUrl), new QueueListener()).join();
            return 101;
        } catch (Exception failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof java.net.http.WebSocketHandshakeException handshake) {
                return handshake.getResponse().statusCode();
            }
            return -1;
        }
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("X-Request-Id", "gw-test")
                .GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String jwt(String subject) throws Exception {
        return jwtWith(subject, null);
    }

    private static String jwtWith(String subject, String extraClaims) throws Exception {
        Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
        String header = url.encodeToString(
                "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = url.encodeToString(
                ("{\"sub\":\"" + subject + "\",\"roles\":[\"USER\"]"
                        + (extraClaims == null ? "" : "," + extraClaims) + ",\"exp\":"
                        + Instant.now().plusSeconds(300).getEpochSecond() + "}")
                        .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(JWT_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return signingInput + "." + url.encodeToString(
                mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
    }

    private static boolean verifyIncoming(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        String target = exchange.getRequestURI().getPath()
                + (exchange.getRequestURI().getRawQuery() == null ? ""
                : "?" + exchange.getRequestURI().getRawQuery());
        String timestamp = exchange.getRequestHeaders().getFirst("X-Bookfriend-Timestamp");
        String nonce = exchange.getRequestHeaders().getFirst("X-Bookfriend-Nonce");
        String signature = exchange.getRequestHeaders().getFirst("X-Bookfriend-Signature");
        return timestamp != null && nonce != null && signature != null
                && HmacSigner.verify(CONTEXT_SECRET, exchange.getRequestMethod(), target,
                timestamp, nonce, body, signature);
    }

    private static boolean verified(HttpExchange exchange) throws IOException {
        if (!verifyIncoming(exchange)) {
            respond(exchange, 401, "{\"detail\":\"bad signature\"}");
            return false;
        }
        return true;
    }

    private static void internalSessionOwners(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        if (!signed(exchange, body)) {
            respond(exchange, 401, "{}");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if ("POST".equalsIgnoreCase(method)) {
            if (REGISTER_FAILS.get()) {
                respond(exchange, 500, "{\"detail\":\"register failed\"}");
                return;
            }
            REGISTERED_BODY.set(new String(body, StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"ok\":true}");
            return;
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            DELETED_TARGET.set(exchange.getRequestURI().getRawPath()
                    + "?" + exchange.getRequestURI().getRawQuery());
            respond(exchange, 200, "{\"ok\":true}");
            return;
        }
        if (path.equals("/internal/session-owners/s1")) {
            respond(exchange, 200, S1_OWNED.get()
                    ? "{\"owned\":true,\"user_id\":42,\"book_id\":7}"
                    : "{\"owned\":true,\"user_id\":99,\"book_id\":7}");
        } else if (path.equals("/internal/session-owners/s2")) {
            respond(exchange, 200, "{\"owned\":true,\"user_id\":99,\"book_id\":7}");
        } else if (path.equals("/internal/session-owners/new1")) {
            respond(exchange, 200, "{\"owned\":true,\"user_id\":42,\"book_id\":7}");
        } else {
            respond(exchange, 200, "{\"owned\":false,\"user_id\":null,\"book_id\":null}");
        }
    }

    private static void internalBooks(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        if (!signed(exchange, body)) {
            respond(exchange, 401, "{}");
            return;
        }
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/internal/books/7")) {
            respond(exchange, 200, "{\"exists\":true,\"book_id\":7,\"owner_user_id\":42}");
        } else if (path.equals("/internal/books/8")) {
            respond(exchange, 200, "{\"exists\":true,\"book_id\":8,\"owner_user_id\":99}");
        } else {
            respond(exchange, 200, "{\"exists\":false,\"book_id\":0,\"owner_user_id\":null}");
        }
    }

    private static boolean signed(HttpExchange exchange, byte[] body) {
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
        return valid;
    }

    private static String first(Map<String, List<String>> headers, String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(entry -> entry.getValue().getFirst())
                .findFirst()
                .orElse(null);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static class QueueListener implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final BlockingQueue<Integer> closeCode = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            messages.add(data.toString());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closeCode.add(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closeCode.add(-1);
        }
    }
}
