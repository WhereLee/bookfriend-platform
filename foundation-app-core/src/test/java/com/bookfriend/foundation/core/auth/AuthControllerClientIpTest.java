package com.bookfriend.foundation.core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.account.domain.Role;
import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.domain.UserStatus;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.account.service.RefreshTokenService;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ForwardedHeaderFilter;





class AuthControllerClientIpTest {

    private static final User USER = new User(42, "u", "hash", "U", Role.USER, UserStatus.ACTIVE,
            false, null, null, null, 0);

    private static String capturedIpHash(String remoteAddr, String forwardedFor) throws Exception {
        AccountService accounts = mock(AccountService.class);
        RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
        JwtIssuer jwt = mock(JwtIssuer.class);
        LoginAttemptGuard loginGuard = mock(LoginAttemptGuard.class);
        when(accounts.authenticate("u", "p")).thenReturn(USER);
        when(jwt.issue(USER)).thenReturn(new JwtIssuer.Issued("access", 900));
        when(refreshTokens.issue(anyLong(), any(), any()))
                .thenReturn(new RefreshTokenService.IssuedToken("raw", LocalDateTime.now()));
        AuthController controller = new AuthController(accounts, refreshTokens, jwt, loginGuard, true);

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        new ForwardedHeaderFilter().doFilter(request, new MockHttpServletResponse(),
                (req, res) -> controller.login(new AuthController.LoginRequest("u", "p"),
                        (HttpServletRequest) req));

        ArgumentCaptor<String> ipHash = ArgumentCaptor.forClass(String.class);
        verify(refreshTokens).issue(eq(42L), any(), ipHash.capture());
        return ipHash.getValue();
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void forwardedClientIpFromGatewayIsHashedInsteadOfProxyAddress() throws Exception {
        assertEquals(sha256("203.0.113.9"), capturedIpHash("10.0.0.5", "203.0.113.9"));
    }

    @Test
    void directConnectionWithoutProxyHeaderKeepsPeerAddress() throws Exception {
        assertEquals(sha256("10.0.0.5"), capturedIpHash("10.0.0.5", null));
    }
}
