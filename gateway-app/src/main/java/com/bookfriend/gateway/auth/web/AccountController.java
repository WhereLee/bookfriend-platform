package com.bookfriend.gateway.auth.web;

import com.bookfriend.gateway.auth.model.IssuedTokens;
import com.bookfriend.gateway.auth.service.AuthService;
import com.bookfriend.gateway.auth.service.RefreshTokenService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reader account self-service: change password and manage signed-in devices (refresh-token
 * families). Only JWT (reader) sessions may use these endpoints; service tokens are rejected.
 */
@RestController
@RequestMapping("/api/me")
@Tag(name = "Account", description = "读者账号自救：修改密码、已登录设备列表与吊销")
public class AccountController {

    private final AuthService authService;
    private final RefreshTokenService refreshTokenService;

    public AccountController(AuthService authService, RefreshTokenService refreshTokenService) {
        this.authService = authService;
        this.refreshTokenService = refreshTokenService;
    }

    @PostMapping("/password")
    public AuthController.TokensView changePassword(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody ChangePasswordRequest request,
            HttpServletRequest httpRequest) {
        requireReaderSession(principal);
        String clientHeader = httpRequest.getHeader("X-BF-Client-Name");
        String clientName = clientHeader == null || clientHeader.isBlank() ? "web-browser" : clientHeader.trim();
        IssuedTokens tokens = authService.changePassword(
                principal.userId(),
                request.currentPassword(),
                request.newPassword(),
                clientName,
                httpRequest.getHeader("User-Agent"));
        return AuthController.TokensView.from(tokens);
    }

    @GetMapping("/sessions")
    public SessionListView sessions(@AuthenticationPrincipal AuthPrincipal principal) {
        requireReaderSession(principal);
        return new SessionListView(refreshTokenService.listSessions(principal.userId()));
    }

    @DeleteMapping("/sessions/{familyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeSession(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable String familyId) {
        requireReaderSession(principal);
        boolean revoked = refreshTokenService.revokeFamilyForUser(principal.userId(), familyId);
        if (!revoked) {
            throw new ApiException(ErrorCode.NOT_FOUND, "会话不存在或已失效");
        }
    }

    private static void requireReaderSession(AuthPrincipal principal) {
        if (principal == null || !AuthPrincipal.TOKEN_TYPE_JWT.equals(principal.tokenType())) {
            throw new ApiException(ErrorCode.FORBIDDEN, "仅登录会话可使用账号安全功能");
        }
    }

    public record ChangePasswordRequest(
            @NotBlank @Size(max = 72) String currentPassword,
            @NotBlank @Size(min = 8, max = 72) String newPassword) {}

    public record SessionListView(List<RefreshTokenService.SessionView> sessions) {}
}
