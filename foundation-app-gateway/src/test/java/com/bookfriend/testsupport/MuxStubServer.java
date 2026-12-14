package com.bookfriend.testsupport;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;





public final class MuxStubServer {

    private MuxStubServer() {
    }

    public static ConfigurableApplicationContext start(
            AtomicReference<Map<String, List<String>>> handshakeHeaders, String secret) {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(Config.class);
        builder.initializers(context -> context.getBeanFactory()
                .registerSingleton("headersRef", new HeadersRef(handshakeHeaders, secret)));
        return builder.run("--server.port=0",
                "--spring.main.web-application-type=servlet",
                "--spring.main.banner-mode=off",
                "--spring.jmx.enabled=false",
                "--logging.level.root=WARN");
    }

    public static int port(ConfigurableApplicationContext context) {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    public static final class HeadersRef {
        public final AtomicReference<Map<String, List<String>>> value;
        public final String secret;

        HeadersRef(AtomicReference<Map<String, List<String>>> value, String secret) {
            this.value = value;
            this.secret = secret;
        }
    }

    @Configuration
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @EnableWebSocket
    static class Config implements WebSocketConfigurer {

        private final AtomicReference<Map<String, List<String>>> handshakeHeaders;
        private final String secret;

        Config(HeadersRef headersRef) {
            this.handshakeHeaders = headersRef.value;
            this.secret = headersRef.secret;
        }

        @Override
        public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
            registry.addHandler(new EchoHandler(), "/api/remote.mux")
                    .addInterceptors(new HeaderCaptureInterceptor(handshakeHeaders, secret))
                    .setAllowedOrigins("*");
        }

        @Bean
        public SecurityFilterChain stubChain(HttpSecurity http) throws Exception {
            http.csrf(AbstractHttpConfigurer::disable)
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }
    }

    static class EchoHandler extends TextWebSocketHandler {
        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
            session.sendMessage(new TextMessage(
                    "{\"type\":\"end\",\"echo\":" + message.getPayload() + "}"));
        }
    }

    static class HeaderCaptureInterceptor implements HandshakeInterceptor {
        private final AtomicReference<Map<String, List<String>>> handshakeHeaders;
        private final String secret;

        HeaderCaptureInterceptor(AtomicReference<Map<String, List<String>>> handshakeHeaders,
                                 String secret) {
            this.handshakeHeaders = handshakeHeaders;
            this.secret = secret;
        }

        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler wsHandler, Map<String, Object> attributes) {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            request.getHeaders().forEach((name, values) ->
                    copy.put(name, new ArrayList<>(values)));
            handshakeHeaders.set(copy);
            String timestamp = first(copy, "X-Bookfriend-Timestamp");
            String nonce = first(copy, "X-Bookfriend-Nonce");
            String signature = first(copy, "X-Bookfriend-Signature");
            if (timestamp == null || nonce == null || signature == null
                    || !com.bookfriend.foundation.common.HmacSigner.verify(secret, "GET",
                    "/api/remote.mux", timestamp, nonce, new byte[0], signature)) {
                response.setStatusCode(org.springframework.http.HttpStatus.UNAUTHORIZED);
                return false;
            }
            String context = first(copy, "X-Bookfriend-Context");
            String contextSignature = first(copy, "X-Bookfriend-Context-Signature");
            if (context == null || contextSignature == null
                    || !contextSignature.equals(com.bookfriend.foundation.common.HmacSigner.hmacHex(
                    secret, context.getBytes(java.nio.charset.StandardCharsets.UTF_8)))) {
                response.setStatusCode(org.springframework.http.HttpStatus.UNAUTHORIZED);
                return false;
            }
            return true;
        }

        private static String first(Map<String, List<String>> headers, String name) {
            return headers.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                    .map(entry -> entry.getValue().get(0))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Exception exception) {
        }
    }
}
