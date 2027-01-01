package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.auth.service.OpsAccountService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** OPS account recovery endpoints. */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Accounts", description = "运营账号协助：重置读者密码（一次性临时密码）")
public class OpsAccountController {

    private final OpsAccountService accountService;

    public OpsAccountController(OpsAccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping("/users/{userId}/reset-password")
    @Operation(summary = "为读者生成一次性临时密码并吊销其全部登录会话")
    public org.springframework.http.ResponseEntity<OpsAccountService.ResetResult> resetPassword(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long userId,
            @Valid @RequestBody ResetPasswordRequest request) {
        // The temporary password is returned exactly once: never cache it anywhere.
        return org.springframework.http.ResponseEntity.ok()
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(accountService.resetPassword(principal.userId(), userId, request.reason()));
    }

    /** OPS-6: reset reason is mandatory and recorded in the audit trail. */
    public record ResetPasswordRequest(
            @NotBlank @Size(max = 120) String reason) {}
}
