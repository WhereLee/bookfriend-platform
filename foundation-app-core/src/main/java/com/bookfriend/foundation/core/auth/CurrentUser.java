package com.bookfriend.foundation.core.auth;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

public final class CurrentUser {

    private CurrentUser() {
    }

    public static long id(Authentication authentication) {
        return Long.parseLong(((JwtAuthenticationToken) authentication).getToken().getSubject());
    }
}
