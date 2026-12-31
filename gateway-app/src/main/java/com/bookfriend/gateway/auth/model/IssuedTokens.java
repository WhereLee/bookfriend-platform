package com.bookfriend.gateway.auth.model;

/** Result of a successful login / registration / refresh / device authorization. */
public record IssuedTokens(String accessToken, String refreshToken, long expiresInSeconds) {}
