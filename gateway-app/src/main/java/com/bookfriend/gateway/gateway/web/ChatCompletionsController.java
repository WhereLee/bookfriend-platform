package com.bookfriend.gateway.gateway.web;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.service.ChatOrchestrator;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** OpenAI-compatible chat completions endpoint (streaming and non-streaming). */
@RestController
@Tag(name = "Gateway", description = "OpenAI 兼容推理网关（流式/非流式、tools 透传）")
public class ChatCompletionsController {

    private final ChatOrchestrator orchestrator;
    private final GatewayProperties properties;

    public ChatCompletionsController(ChatOrchestrator orchestrator, GatewayProperties properties) {
        this.orchestrator = orchestrator;
        this.properties = properties;
    }

    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void completions(
            @AuthenticationPrincipal AuthPrincipal principal, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        if (principal == null) {
            throw new ApiException(ErrorCode.TOKEN_INVALID);
        }
        long limit = properties.getLimits().getRequestBodyBytes();
        if (request.getContentLengthLong() > limit) {
            throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE);
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes((int) Math.min(Integer.MAX_VALUE, limit + 1));
        }
        if (body.length > limit) {
            throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE);
        }
        orchestrator.handle(body, principal, request.getHeader("X-BF-Client-Feature"), response);
    }
}
