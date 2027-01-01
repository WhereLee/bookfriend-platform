package com.bookfriend.gateway.common.security;

/**
 * Authenticated caller of {@code /api/*} and {@code /v1/*}.
 *
 * @param tokenType {@code JWT} for access tokens, {@code SERVICE_TOKEN} for {@code sk-bf-} tokens
 * @param tokenId service token row id, or {@code null} for JWT callers
 */
public record AuthPrincipal(long userId, String email, String role, String tokenType, Long tokenId) {

    public static final String TOKEN_TYPE_JWT = "JWT";
    public static final String TOKEN_TYPE_SERVICE = "SERVICE_TOKEN";
}
