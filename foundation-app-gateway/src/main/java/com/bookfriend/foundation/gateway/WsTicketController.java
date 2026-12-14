package com.bookfriend.foundation.gateway;

import java.nio.charset.StandardCharsets;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WsTicketController {

    private final CoreInternalClient core;
    private final WsTicketService tickets;

    public WsTicketController(CoreInternalClient core, WsTicketService tickets) {
        this.core = core;
        this.tickets = tickets;
    }

    @PostMapping("/api/ws-tickets")
    public ResponseEntity<String> issue(@RequestBody(required = false) TicketRequest request,
                                        @AuthenticationPrincipal Jwt jwt,
                                        jakarta.servlet.http.HttpServletRequest servletRequest) {
        String requestId = GatewaySecurityConfig.requestId(servletRequest);
        long userId;
        try {
            userId = Long.parseLong(jwt.getSubject());
        } catch (RuntimeException invalidSubject) {
            return error(401, "UNAUTHORIZED", "未认证", "", requestId);
        }
        String sessionId = request == null ? null : request.session_id();
        if (sessionId == null || sessionId.isBlank()) {
            return error(422, "VALIDATION_FAILED", "输入不合法", "session_id 不能为空", requestId);
        }
        try {
            CoreInternalClient.SessionOwner owner = core.sessionOwner(sessionId);
            if (!owner.owned() || owner.userId() == null || owner.userId() != userId) {
                return error(404, "NOT_FOUND", "会话不存在", "", requestId);
            }
            String ticket = tickets.issue(userId, sessionId);
            String body = "{\"ticket\":\"" + ticket + "\",\"expires_in\":"
                    + tickets.ttlSeconds() + "}";
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (CoreInternalClient.CoreUnavailableException unavailable) {
            return error(503, "UNAVAILABLE", "归属服务不可用", unavailable.getMessage(), requestId);
        }
    }

    private static ResponseEntity<String> error(int status, String code, String message,
                                                String detail, String requestId) {
        String body = GatewayErrors.body(code, message, detail, requestId);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(new String(body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
    }

    public record TicketRequest(String session_id) {
    }
}
