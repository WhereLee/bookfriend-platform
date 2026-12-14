package com.bookfriend.foundation.gateway;

import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;
import org.springframework.web.socket.server.support.WebSocketHttpRequestHandler;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;

@Configuration
public class GatewayWebSocketConfig {

    static final int MAX_MESSAGE_BYTES = 4 * 1024 * 1024;


    @Bean
    public HandlerMapping muxHandlerMapping(MuxProxyHandler handler, MuxHandshakeInterceptor interceptor) {
        WebSocketHttpRequestHandler requestHandler = new WebSocketHttpRequestHandler(
                handler, new DefaultHandshakeHandler());
        requestHandler.setHandshakeInterceptors(List.of(interceptor));
        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setOrder(-1);
        mapping.setUrlMap(Map.of("/api/remote.mux", requestHandler));
        return mapping;
    }

    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(MAX_MESSAGE_BYTES);
        container.setMaxBinaryMessageBufferSize(MAX_MESSAGE_BYTES);
        container.setMaxSessionIdleTimeout(0L);
        return container;
    }
}
