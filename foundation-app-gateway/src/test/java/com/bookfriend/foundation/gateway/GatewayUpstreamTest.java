package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;




class GatewayUpstreamTest {

    private HttpServer base;
    private HttpServer evil;
    private final List<String> baseTargets = new CopyOnWriteArrayList<>();
    private final AtomicInteger evilHits = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        base = stub(baseTargets, null);
        evil = stub(new CopyOnWriteArrayList<>(), evilHits);
    }

    private static HttpServer stub(List<String> targets, AtomicInteger counter) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (counter != null) {
                counter.incrementAndGet();
            }
            String query = exchange.getRequestURI().getRawQuery();
            targets.add(exchange.getRequestURI().getRawPath()
                    + (query == null ? "" : "?" + query));
            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return server;
    }

    @AfterEach
    void stop() {
        base.stop(0);
        evil.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + base.getAddress().getPort();
    }

    private int evilPort() {
        return evil.getAddress().getPort();
    }

    @Test
    void legitimatePathAndQueryReachBaseUnchanged() throws Exception {
        GatewayUpstream upstream = new GatewayUpstream();
        upstream.send(baseUrl(), "/api/books/7/pages?limit=10", "GET", Map.of(), new byte[0]);
        assertEquals(List.of("/api/books/7/pages?limit=10"), baseTargets);
        assertEquals(0, evilHits.get());
    }

    @Test
    void dotSegmentsAreResolvedInsideBaseOrigin() throws Exception {
        GatewayUpstream upstream = new GatewayUpstream();
        upstream.send(baseUrl(), "/api/x/../internal/admin", "GET", Map.of(), new byte[0]);
        upstream.send(baseUrl(), "/api/../internal/admin", "GET", Map.of(), new byte[0]);
        assertEquals(List.of("/api/internal/admin", "/internal/admin"), baseTargets);
        assertEquals(0, evilHits.get());
    }

    @Test
    void authorityOverrideCannotRedirectUpstream() throws Exception {
        GatewayUpstream upstream = new GatewayUpstream();
        String target = "//127.0.0.1:" + evilPort() + "/stolen";
        assertThrows(IllegalArgumentException.class,
                () -> upstream.send(baseUrl(), target, "GET", Map.of(), new byte[0]));
        assertThrows(IllegalArgumentException.class,
                () -> upstream.send(baseUrl(), "///127.0.0.1:" + evilPort() + "/stolen",
                        "GET", Map.of(), new byte[0]));
        assertThrows(IllegalArgumentException.class,
                () -> upstream.send(baseUrl(), "http://127.0.0.1:" + evilPort() + "/stolen",
                        "GET", Map.of(), new byte[0]));
        assertEquals(0, evilHits.get(), "不得转发到 base 之外的主机");
        assertEquals(0, baseTargets.size(), "被拒绝的目标不得发出任何上游请求");
    }

    @Test
    void encodedDotSegmentsAndSeparatorsAreRejected() {
        GatewayUpstream upstream = new GatewayUpstream();
        List<String> attacks = List.of(
                "/api/%2e%2e/internal/admin",
                "/api/%2E%2E/internal/admin",
                "/api/..%2finternal/admin",
                "/api/%2e%2e%2finternal/admin",
                "/api/%5c..%5cinternal/admin",
                "/api/books/7%00",
                "/api/books\\..\\admin");
        for (String attack : attacks) {
            assertThrows(IllegalArgumentException.class,
                    () -> upstream.send(baseUrl(), attack, "GET", Map.of(), new byte[0]),
                    "必须拒绝: " + attack);
        }
        assertEquals(0, baseTargets.size());
        assertEquals(0, evilHits.get());
    }

    @Test
    void resolveTargetValidatesBaseAndKeepsBasePath() {
        assertThrows(IllegalArgumentException.class,
                () -> GatewayUpstream.resolveTarget("http://user:pass@127.0.0.1:9000", "/x"));
        assertThrows(IllegalArgumentException.class,
                () -> GatewayUpstream.resolveTarget("ftp://127.0.0.1:9000", "/x"));
        assertThrows(IllegalArgumentException.class,
                () -> GatewayUpstream.resolveTarget("http://127.0.0.1:9000?q=1", "/x"));
        assertEquals(URI.create("http://127.0.0.1:9000/prefix/books/7"),
                GatewayUpstream.resolveTarget("http://127.0.0.1:9000/prefix/", "/books/7"));
        assertEquals(URI.create("http://127.0.0.1:9000/x?%2B=1"),
                GatewayUpstream.resolveTarget("http://127.0.0.1:9000", "/x?%2B=1"));
    }
}
