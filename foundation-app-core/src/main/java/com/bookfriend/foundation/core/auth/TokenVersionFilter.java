package com.bookfriend.foundation.core.auth;

import com.bookfriend.foundation.core.web.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class TokenVersionFilter extends OncePerRequestFilter {

    private final TokenVersionService versions;

    public TokenVersionFilter(TokenVersionService versions) {
        this.versions = versions;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/api/auth/login") || path.equals("/api/auth/register")
                || path.equals("/api/auth/refresh");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwt) {
            long userId;
            try {
                userId = Long.parseLong(jwt.getToken().getSubject());
            } catch (RuntimeException invalidSubject) {
                reject(response, request);
                return;
            }
            Number claim = jwt.getToken().getClaim("ver");
            int claimedVersion = claim == null ? 0 : claim.intValue();
            TokenVersionService.TokenSnapshot snapshot = versions.loadAndCache(userId);
            if (!snapshot.exists() || !"ACTIVE".equals(snapshot.status())
                    || snapshot.version() != claimedVersion) {
                reject(response, request);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        if (requestId == null || requestId.isBlank()) {
            requestId = request.getHeader(RequestIdFilter.HEADER);
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        String safeId = requestId == null ? "" : requestId.replace("\\", "\\\\").replace("\"", "\\\"");
        response.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"令牌已失效\","
                + "\"detail\":\"token_version_revoked\",\"requestId\":\"" + safeId + "\"}");
    }
}
