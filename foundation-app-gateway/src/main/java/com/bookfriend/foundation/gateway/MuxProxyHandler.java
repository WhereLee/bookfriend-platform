package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.HmacSigner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;





@Component
public class MuxProxyHandler extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(MuxProxyHandler.class);
    private static final long MAX_FIRST_FRAME_BYTES = 4L * 1024 * 1024;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final JsonMapper json;
    private final CoreInternalClient core;
    private final String upstreamBaseUrl;
    private final String secret;
    private final long lifetimeMinutes;
    private final Counter rejected;
    private final Counter connections;
    private final AtomicInteger active = new AtomicInteger();

    private final Map<String, Bridge> bridges = new ConcurrentHashMap<>();
    private final Map<WebSocket, Bridge> byUpstream = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mux-lifetime");
        thread.setDaemon(true);
        return thread;
    });

    public MuxProxyHandler(JsonMapper json, CoreInternalClient core, MeterRegistry metrics,
                           org.springframework.core.env.Environment environment,
                           @Value("${bookfriend.gateway.python-base-url:http://python-ai:8000}") String pythonBaseUrl,
                           @Value("${bookfriend.gateway.python-ws-base-url:}") String pythonWsBaseUrl,
                           @Value("${bookfriend.gateway.context-secret:}") String secret,
                           @Value("${bookfriend.gateway.mux-max-lifetime-minutes:30}") long lifetimeMinutes) {
        this.json = json;
        this.core = core;
        String wsBase = pythonWsBaseUrl == null || pythonWsBaseUrl.isBlank()
                ? pythonBaseUrl : pythonWsBaseUrl;
        this.upstreamBaseUrl = wsBase.replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret;
        if (environment.matchesProfiles("prod") && InternalSecrets.isDevPlaceholder(this.secret)) {
            throw InternalSecrets.prodGuardFailure();
        }
        this.lifetimeMinutes = lifetimeMinutes;
        this.rejected = metrics.counter("gateway_mux_rejected_total");
        this.connections = metrics.counter("gateway_mux_connections_total");
        metrics.gauge("gateway_mux_active", active);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession browser) throws Exception {
        long userId = (Long) browser.getAttributes().get(MuxHandshakeInterceptor.ATTR_USER_ID);
        String sessionId = (String) browser.getAttributes().get(MuxHandshakeInterceptor.ATTR_SESSION_ID);
        if (secret.isBlank()) {
            close(browser, new CloseStatus(1011, "internal auth not configured"));
            return;
        }
        WebSocket upstream;
        try {
            upstream = connectUpstream(userId);
        } catch (Exception failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            if (cause instanceof java.net.http.WebSocketHandshakeException handshake) {
                log.error("mux upstream handshake rejected session={} status={}",
                        sessionId, handshake.getResponse().statusCode());
            } else {
                log.error("mux upstream connect failed session={}", sessionId, failure);
            }
            close(browser, new CloseStatus(1011, "upstream unavailable"));
            return;
        }
        Bridge bridge = new Bridge(browser, userId, sessionId, upstream);
        bridges.put(browser.getId(), bridge);
        byUpstream.put(upstream, bridge);
        active.incrementAndGet();
        connections.increment();
        if (!browser.isOpen()) {
            close(browser, new CloseStatus(1001, "closed during setup"));
            return;
        }
        bridge.lifetime = scheduler.schedule(
                () -> close(browser, new CloseStatus(1000, "connection lifetime reached")),
                lifetimeMinutes, TimeUnit.MINUTES);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Bridge bridge = bridges.get(session.getId());
        if (bridge == null) {
            return;
        }
        if (!bridge.validated.get()) {
            synchronized (bridge) {
                if (!bridge.validated.get()) {
                    bridge.firstFrame.append(message.getPayload());
                    if (bridge.firstFrame.length() > MAX_FIRST_FRAME_BYTES) {
                        rejected.increment();
                        close(session, new CloseStatus(1008, "PROTOCOL_ERROR"));
                        return;
                    }
                    if (!message.isLast()) {
                        return;
                    }
                    String raw = bridge.firstFrame.toString();
                    if (!validOpenFrame(raw, bridge)) {
                        rejected.increment();
                        close(session, new CloseStatus(1008, "ACCESS_DENIED"));
                        return;
                    }
                    bridge.validated.set(true);
                    sendText(bridge, raw, true);
                    return;
                }
            }
        }
        sendText(bridge, message.getPayload(), message.isLast());
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        Bridge bridge = bridges.get(session.getId());
        if (bridge == null) {
            return;
        }
        if (!bridge.validated.get()) {
            rejected.increment();
            close(session, new CloseStatus(1008, "PROTOCOL_ERROR"));
            return;
        }
        ByteBuffer payload = message.getPayload();
        byte[] bytes = new byte[payload.remaining()];
        payload.get(bytes);
        try {
            bridge.upstream.sendBinary(ByteBuffer.wrap(bytes), message.isLast());
        } catch (RuntimeException failure) {
            close(bridge.browser, new CloseStatus(1011, "upstream send failed"));
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("mux browser transport error session={}", session.getId(), exception);
        close(session, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Bridge bridge = bridges.get(session.getId());
        if (bridge == null) {
            return;
        }
        cleanup(bridge);
        if (bridge.closed.compareAndSet(false, true)) {
            try {
                bridge.upstream.sendClose(status.getCode(), reason(status));
            } catch (RuntimeException ignored) {
            }
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        for (Bridge bridge : bridges.values()) {
            close(bridge.browser, new CloseStatus(1001, "gateway shutting down"));
        }
        scheduler.shutdownNow();
    }

    private WebSocket connectUpstream(long userId) throws Exception {
        String target = "/api/remote.mux";
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = HmacSigner.sign(secret, "GET", target, timestamp, nonce, new byte[0]);
        long exp = Instant.now().plusSeconds(60).getEpochSecond();
        String contextPayload = "{\"sub\":\"" + userId + "\",\"exp\":" + exp + "}";
        String context = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(contextPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String contextSignature = HmacSigner.hmacHex(secret,
                context.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String wsUrl = upstreamBaseUrl.replaceFirst("^http", "ws") + target;
        return http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .header(CoreInternalClient.TS_HEADER, timestamp)
                .header(CoreInternalClient.NONCE_HEADER, nonce)
                .header(CoreInternalClient.SIG_HEADER, signature)
                .header("X-Bookfriend-Context", context)
                .header("X-Bookfriend-Context-Signature", contextSignature)
                .buildAsync(URI.create(wsUrl), new UpstreamListener())
                .get(6, TimeUnit.SECONDS);
    }

    private boolean validOpenFrame(String raw, Bridge bridge) {
        try {
            JsonNode frame = json.readTree(raw);
            if (!"open".equals(frame.path("type").asText())
                    || !bridge.sessionId.equals(frame.path("sessionId").asText())
                    || frame.path("streamId").asText().isBlank()) {
                return false;
            }
            CoreInternalClient.SessionOwner owner = core.sessionOwner(bridge.sessionId);
            return owner.owned() && owner.userId() != null && owner.userId() == bridge.userId;
        } catch (Exception invalid) {
            return false;
        }
    }

    private void sendText(Bridge bridge, String payload, boolean last) {
        try {
            bridge.upstream.sendText(payload, last).whenComplete((socket, failure) -> {
                if (failure != null) {
                    close(bridge.browser, new CloseStatus(1011, "upstream send failed"));
                }
            });
        } catch (RuntimeException failure) {
            close(bridge.browser, new CloseStatus(1011, "upstream send failed"));
        }
    }

    private Bridge bridgeOf(WebSocket socket) {
        return byUpstream.get(socket);
    }

    private void cleanup(Bridge bridge) {
        if (!bridge.cleaned.compareAndSet(false, true)) {
            return;
        }
        bridges.remove(bridge.browser.getId(), bridge);
        byUpstream.remove(bridge.upstream, bridge);
        active.decrementAndGet();
        if (bridge.lifetime != null) {
            bridge.lifetime.cancel(false);
        }
    }

    private void close(WebSocketSession browser, CloseStatus status) {
        Bridge bridge = bridges.get(browser.getId());
        try {
            if (browser.isOpen()) {
                browser.close(status);
            }
        } catch (Exception ignored) {
        }
        if (bridge != null) {
            cleanup(bridge);
            if (bridge.closed.compareAndSet(false, true)) {
                try {
                    bridge.upstream.sendClose(status.getCode(), reason(status));
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private static String reason(CloseStatus status) {
        String reason = status.getReason();
        return reason == null ? "" : reason;
    }

    private final class UpstreamListener implements WebSocket.Listener {

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            Bridge bridge = bridgeOf(webSocket);
            if (bridge != null) {
                try {
                    synchronized (bridge) {
                        bridge.browser.sendMessage(new TextMessage(data, last));
                    }
                } catch (Exception failure) {
                    close(bridge.browser, new CloseStatus(1011, "browser send failed"));
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            Bridge bridge = bridgeOf(webSocket);
            if (bridge != null) {
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                try {
                    synchronized (bridge) {
                        bridge.browser.sendMessage(new BinaryMessage(ByteBuffer.wrap(bytes), last));
                    }
                } catch (Exception failure) {
                    close(bridge.browser, new CloseStatus(1011, "browser send failed"));
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            Bridge bridge = bridgeOf(webSocket);
            if (bridge != null && bridge.closed.compareAndSet(false, true)) {
                try {
                    if (bridge.browser.isOpen()) {
                        bridge.browser.close(new CloseStatus(statusCode, reason));
                    }
                } catch (Exception ignored) {
                }
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            Bridge bridge = bridgeOf(webSocket);
            if (bridge != null) {
                log.warn("mux upstream error session={}", bridge.sessionId, error);
                close(bridge.browser, new CloseStatus(1011, "upstream error"));
            }
        }
    }

    private static final class Bridge {
        final WebSocketSession browser;
        final long userId;
        final String sessionId;
        final WebSocket upstream;
        final AtomicBoolean validated = new AtomicBoolean();
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicBoolean cleaned = new AtomicBoolean();
        final StringBuilder firstFrame = new StringBuilder();
        volatile ScheduledFuture<?> lifetime;

        Bridge(WebSocketSession browser, long userId, String sessionId, WebSocket upstream) {
            this.browser = browser;
            this.userId = userId;
            this.sessionId = sessionId;
            this.upstream = upstream;
        }
    }
}
