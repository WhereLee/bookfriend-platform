package com.bookfriend.gateway.auth.model;

/** Authenticated user plus freshly issued tokens. */
public record SessionResult(long userId, String email, String role, IssuedTokens tokens, boolean mustChangePassword) {}
