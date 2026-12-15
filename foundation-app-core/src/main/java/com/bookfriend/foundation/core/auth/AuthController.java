package com.bookfriend.foundation.core.auth;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountExceptions;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.account.service.RefreshTokenService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AccountService accounts;
    private final RefreshTokenService refreshTokens;
    private final JwtIssuer jwt;
    private final LoginAttemptGuard loginGuard;
    private final TokenVersionService tokenVersions;
    private final boolean registrationEnabled;

    @Autowired
    public AuthController(AccountService accounts, RefreshTokenService refreshTokens, JwtIssuer jwt,
                          LoginAttemptGuard loginGuard, TokenVersionService tokenVersions,
                          @Value("${bookfriend.auth.registration-enabled:true}") boolean registrationEnabled) {
        this.accounts = accounts;
        this.refreshTokens = refreshTokens;
        this.jwt = jwt;
        this.loginGuard = loginGuard;
        this.tokenVersions = tokenVersions;
        this.registrationEnabled = registrationEnabled;
    }

    public AuthController(AccountService accounts, RefreshTokenService refreshTokens, JwtIssuer jwt,
                          LoginAttemptGuard loginGuard, boolean registrationEnabled) {
        this(accounts, refreshTokens, jwt, loginGuard, null, registrationEnabled);
    }

    @PostMapping("/register")
    public ResponseEntity<TokenResponse> register(@Valid @RequestBody RegisterRequest body,
                                                  HttpServletRequest request) {
        if (!registrationEnabled) {
            throw new AccountExceptions.RegistrationClosedException();
        }
        User user = accounts.register(body.username(), body.password(), body.displayName());
        return ResponseEntity.status(HttpStatus.CREATED).body(tokens(user, request));
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        String clientIp = request.getRemoteAddr();
        loginGuard.assertAllowed(body.username(), clientIp);
        try {
            User user = accounts.authenticate(body.username(), body.password());
            loginGuard.resetAccount(body.username());
            return tokens(user, request);
        } catch (AccountExceptions.InvalidCredentialsException error) {
            loginGuard.recordFailure(body.username(), clientIp);
            throw error;
        }
    }

    @PostMapping("/refresh")
    public TokenResponse refresh(@Valid @RequestBody RefreshRequest body, HttpServletRequest request) {
        RefreshTokenService.Rotation rotation =
                refreshTokens.rotate(body.refreshToken(), uaHash(request), ipHash(request));
        User user = accounts.findById(rotation.userId())
                .orElseThrow(AccountExceptions.InvalidCredentialsException::new);
        if (user.status() != com.bookfriend.foundation.account.domain.UserStatus.ACTIVE) {
            refreshTokens.revokeAll(user.id());
            throw new AccountExceptions.InvalidCredentialsException();
        }
        JwtIssuer.Issued access = jwt.issue(user);
        return new TokenResponse(access.token(), rotation.raw(), "Bearer",
                access.expiresInSeconds(), UserView.from(user));
    }

    @PostMapping("/change-password")
    public ResponseEntity<Void> changePassword(@Valid @RequestBody ChangePasswordRequest body,
                                               Authentication authentication) {
        long userId = Long.parseLong(((JwtAuthenticationToken) authentication).getToken().getSubject());
        accounts.changePassword(userId, body.currentPassword(), body.newPassword());
        if (tokenVersions != null) {
            tokenVersions.invalidate(userId);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(Authentication authentication) {
        long userId = Long.parseLong(((JwtAuthenticationToken) authentication).getToken().getSubject());
        accounts.logout(userId);
        if (tokenVersions != null) {
            tokenVersions.invalidate(userId);
        }
        return ResponseEntity.noContent().build();
    }

    private TokenResponse tokens(User user, HttpServletRequest request) {
        JwtIssuer.Issued access = jwt.issue(user);
        RefreshTokenService.IssuedToken refresh =
                refreshTokens.issue(user.id(), uaHash(request), ipHash(request));
        return new TokenResponse(access.token(), refresh.raw(), "Bearer",
                access.expiresInSeconds(), UserView.from(user));
    }

    private static String uaHash(HttpServletRequest request) {
        return hash(request.getHeader("User-Agent"));
    }

    private static String ipHash(HttpServletRequest request) {
        return hash(request.getRemoteAddr());
    }

    private static String hash(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    public record RegisterRequest(
            @NotBlank @Size(max = 64) String username,
            @NotBlank String password,
            @Size(max = 64) String displayName) {
    }

    public record LoginRequest(
            @NotBlank String username,
            @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    public record ChangePasswordRequest(
            @NotBlank String currentPassword,
            @NotBlank String newPassword) {
    }

    public record TokenResponse(String accessToken, String refreshToken, String tokenType,
                                long expiresInSeconds, UserView user) {
    }

    public record UserView(long id, String username, String displayName, String role,
                           boolean mustChangePassword) {
        static UserView from(User user) {
            return new UserView(user.id(), user.username(), user.displayName(),
                    user.role().name(), user.mustChangePassword());
        }
    }
}
