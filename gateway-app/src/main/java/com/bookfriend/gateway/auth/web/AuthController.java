package com.bookfriend.gateway.auth.web;

import com.bookfriend.gateway.auth.model.IssuedTokens;
import com.bookfriend.gateway.auth.model.SessionResult;
import com.bookfriend.gateway.auth.service.AuthRateLimiter;
import com.bookfriend.gateway.auth.service.AuthService;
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
    private final AuthRateLimiter rateLimiter;

    public AuthController(AuthService authService, AuthRateLimiter rateLimiter) {
        this.authService = authService;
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
            String accessToken, String refreshToken, String tokenType, long expiresIn, UserView user) {
        static SessionView from(SessionResult session) {
            IssuedTokens tokens = session.tokens();
            return new SessionView(
                    tokens.accessToken(),
                    tokens.refreshToken(),
                    "Bearer",
                    tokens.expiresInSeconds(),
                    new UserView(session.userId(), session.email(), session.role()));
        }
    }
}
