package com.bookfriend.gateway.auth.security;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** Spring Security authentication backed by {@link AuthPrincipal}; authorities derive from the user role. */
public class AuthPrincipalAuthenticationToken extends AbstractAuthenticationToken {

    private final transient AuthPrincipal principal;

    public AuthPrincipalAuthenticationToken(AuthPrincipal principal) {
        super(List.of(new SimpleGrantedAuthority("ROLE_" + principal.role())));
        this.principal = principal;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public AuthPrincipal getPrincipal() {
        return principal;
    }
}
