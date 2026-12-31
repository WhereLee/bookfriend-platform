package com.bookfriend.virtualpay.support;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;

/** Loopback callback receiver with scripted responses (status/body) and captured requests. */
public final class NotifyReceiver implements AutoCloseable {

    private final HttpServer server;
    private final Queue<ScriptedResponse> script = new ConcurrentLinkedQueue<>();
    private final List<ReceivedCallback> received = Collections.synchronizedList(new ArrayList<>());
    private volatile ScriptedResponse fallback = new ScriptedResponse(200, "{\"code\":\"SUCCESS\"}");

    public NotifyReceiver() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/vp-callback", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            Headers raw = exchange.getRequestHeaders();
            raw.forEach((name, values) -> headers.put(name.toLowerCase(), values.get(0)));
            received.add(new ReceivedCallback(headers, new String(body, StandardCharsets.UTF_8)));
            ScriptedResponse response = script.poll();
            if (response == null) {
                response = fallback;
            }
            byte[] out = response.body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            try (exchange) {
                exchange.sendResponseHeaders(response.status, out.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
        });
        server.start();
    }

    public String notifyUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/vp-callback";
    }

    public void enqueueResponse(int status, String body) {
        script.add(new ScriptedResponse(status, body));
    }

    public void setFallback(int status, String body) {
        this.fallback = new ScriptedResponse(status, body);
    }

    public void reset() {
        script.clear();
        received.clear();
        fallback = new ScriptedResponse(200, "{\"code\":\"SUCCESS\"}");
    }

    public List<ReceivedCallback> received() {
        return received;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private record ScriptedResponse(int status, String body) {}

    public record ReceivedCallback(Map<String, String> headers, String body) {
        public String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }
}
