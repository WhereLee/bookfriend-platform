package com.bookfriend.foundation.core.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.common.HmacSigner;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PythonImportClientWireTest {

    private static final String SECRET = "wire-test-secret-0123456789";
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void signsAndPostsImport() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/books/import", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String timestamp = exchange.getRequestHeaders().getFirst(InternalHmacFilter.TS_HEADER);
            String nonce = exchange.getRequestHeaders().getFirst(InternalHmacFilter.NONCE_HEADER);
            String signature = exchange.getRequestHeaders().getFirst(InternalHmacFilter.SIG_HEADER);
            boolean ok = timestamp != null && nonce != null && nonce.length() >= 16
                    && HmacSigner.verify(SECRET, "POST", "/internal/books/import", timestamp, nonce,
                    body, signature)
                    && Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) <= 300
                    && new String(body, StandardCharsets.UTF_8).contains("\"book_id\":42");
            byte[] response = "{\"job_id\":\"job-1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(ok ? 200 : 401, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        PythonImportClient client = new PythonImportClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), SECRET);
        String response = client.importBook(7, 42, "a/b.txt", "sha", "书名", 9);
        assertTrue(response.contains("job-1"));
    }

    @Test
    void quotesAndControlCharactersStillProduceValidJsonWithSameWireShape() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/books/import", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            captured.set(new String(body, StandardCharsets.UTF_8));
            byte[] response = "{\"job_id\":\"job-2\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        PythonImportClient client = new PythonImportClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), SECRET);

        String storagePath = "dir/\"a\"\nb.txt";
        String sha256 = "sha\"1\t2";
        String title = "书\"名\nX\\Y\r";
        String response = client.importBook(7, 42, storagePath, sha256, title, 9);
        assertTrue(response.contains("job-2"));

        JsonNode node = JsonMapper.builder().build().readTree(captured.get());
        assertEquals(List.of("upload_id", "book_id", "storage_path", "sha256", "title",
                "owner_user_id"), new ArrayList<>(node.propertyNames()),
                "wire 字段名与顺序必须与既有形状完全一致");
        assertEquals(7L, node.get("upload_id").asLong());
        assertEquals(42L, node.get("book_id").asLong());
        assertEquals(9L, node.get("owner_user_id").asLong());
        assertEquals(storagePath, node.get("storage_path").asString());
        assertEquals(sha256, node.get("sha256").asString());
        assertEquals(title, node.get("title").asString());
    }
}
