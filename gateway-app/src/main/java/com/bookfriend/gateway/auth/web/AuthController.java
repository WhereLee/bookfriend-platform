package com.bookfriend.gateway.auth.web;

import com.bookfriend.gateway.auth.model.IssuedTokens;
import com.bookfriend.gateway.auth.model.SessionResult;
import com.bookfriend.gateway.auth.service.AuthRateLimiter;
import com.bookfriend.gateway.auth.service.AuthService;
import com.bookfriend.gateway.auth.service.PasswordResetService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reader registration, password login and refresh-token rotation. */
@RestController
@RequestMapping("/api/auth")
@Tag(name = "Auth", description = "读者鉴权：注册/登录/刷新/登出")
public class AuthController {

    private final AuthService authService;
    private final PasswordResetService passwordResetService;
    private final AuthRateLimiter rateLimiter;

    public AuthController(
            AuthService authService, PasswordResetService passwordResetService, AuthRateLimiter rateLimiter) {
        this.authService = authService;
        this.passwordResetService = passwordResetService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public SessionView register(@Valid @RequestBody RegisterRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkRegister(httpRequest.getRemoteAddr());
        return SessionView.from(authService.register(request.email(), request.password()));
    }

    @PostMapping("/login")
    public SessionView login(@Valid @RequestBody LoginRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkLogin(httpRequest.getRemoteAddr(), request.email());
        String clientHeader = httpRequest.getHeader("X-BF-Client-Name");
        String clientName = clientHeader == null || clientHeader.isBlank() ? "web-browser" : clientHeader.trim();
        return SessionView.from(authService.login(
                request.email(), request.password(), clientName, httpRequest.getHeader("User-Agent")));
    }

    @PostMapping("/refresh")
    public TokensView refresh(@Valid @RequestBody RefreshRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkTokenRefresh(httpRequest.getRemoteAddr());
        return TokensView.from(authService.refresh(request.refreshToken()));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest request) {
        authService.logout(request.refreshToken());
    }

    @PostMapping("/password/forgot")
    public ForgotResponse forgotPassword(@Valid @RequestBody ForgotRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkPasswordForgot(httpRequest.getRemoteAddr(), request.email());
        passwordResetService.requestReset(request.email());
        // Same answer for existing and unknown accounts: never confirm whether an email is registered.
        return new ForgotResponse("如果该邮箱已注册，我们已发送 6 位验证码（10 分钟内有效）。");
    }

    @PostMapping("/password/reset")
    public ResetResponse resetPassword(@Valid @RequestBody ResetRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkPasswordReset(httpRequest.getRemoteAddr());
        passwordResetService.resetPassword(request.email(), request.code(), request.newPassword());
        return new ResetResponse("密码已重置，请使用新密码重新登录。");
    }

    public record ForgotRequest(
            @NotBlank @Email @Size(max = 254) String email) {}

    public record ForgotResponse(String message) {}

    public record ResetRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(max = 6) String code,
            @NotBlank @Size(min = 8, max = 72) String newPassword) {}

    public record ResetResponse(String message) {}

    public record RegisterRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 72) String password) {}

    public record LoginRequest(
            @NotBlank @Email String email, @NotBlank String password) {}

    public record RefreshRequest(@NotBlank String refreshToken) {}

    public record UserView(long id, String email, String role) {}

    public record TokensView(String accessToken, String refreshToken, String tokenType, long expiresIn) {
        public static TokensView from(IssuedTokens tokens) {
            return new TokensView(tokens.accessToken(), tokens.refreshToken(), "Bearer", tokens.expiresInSeconds());
        }
    }

    public record SessionView(
            String accessToken,
            String refreshToken,
            String tokenType,
            long expiresIn,
            UserView user,
            boolean mustChangePassword) {
        static SessionView from(SessionResult session) {
            IssuedTokens tokens = session.tokens();
            return new SessionView(
                    tokens.accessToken(),
                    tokens.refreshToken(),
                    "Bearer",
                    tokens.expiresInSeconds(),
                    new UserView(session.userId(), session.email(), session.role()),
                    session.mustChangePassword());
        }
    }
}
