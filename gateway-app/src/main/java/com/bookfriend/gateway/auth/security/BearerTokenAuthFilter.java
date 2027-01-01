package com.bookfriend.gateway.auth.security;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Parses {@code Authorization: Bearer <token>} for one filter chain and populates the security
 * context. A missing header continues anonymously (the entry point decides 401); an invalid or
 * revoked credential fails immediately with the chain's error envelope.
 */
public class BearerTokenAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(BearerTokenAuthFilter.class);
    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    /** Writes the chain-specific error envelope (API envelope or OpenAI envelope). */
    public interface FailureWriter {
        void write(HttpServletResponse response, ErrorCode errorCode, String message) throws IOException;
    }

    private final BearerAuthenticator authenticator;
    private final FailureWriter failureWriter;
    private final boolean allowServiceToken;
    private final String[] pathPrefixes;

    public BearerTokenAuthFilter(
            BearerAuthenticator authenticator,
            FailureWriter failureWriter,
            boolean allowServiceToken,
            String... pathPrefixes) {
        this.authenticator = authenticator;
        this.failureWriter = failureWriter;
        this.allowServiceToken = allowServiceToken;
        this.pathPrefixes = pathPrefixes.clone();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        for (String prefix : pathPrefixes) {
            if (uri.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            filterChain.doFilter(request, response);
            return;
        }
        String header = request.getHeader(HEADER);
        if (header == null || !header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            filterChain.doFilter(request, response);
            return;
        }
        String token = header.substring(PREFIX.length()).trim();
        if (token.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }
        try {
            AuthPrincipal principal = authenticator.authenticate(token, allowServiceToken, request.getRequestURI());
            SecurityContextHolder.getContext().setAuthentication(new AuthPrincipalAuthenticationToken(principal));
            filterChain.doFilter(request, response);
        } catch (ApiException e) {
            SecurityContextHolder.clearContext();
            log.warn(
                    "authorization rejected",
                    StructuredArguments.kv("event", "authorization_rejected"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("reason", e.errorCode().code()),
                    StructuredArguments.kv("path", request.getRequestURI()));
            failureWriter.write(response, e.errorCode(), e.getMessage());
        }
    }
}
