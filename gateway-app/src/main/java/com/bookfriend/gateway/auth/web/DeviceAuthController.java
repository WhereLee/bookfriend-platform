package com.bookfriend.gateway.auth.web;

import com.bookfriend.gateway.auth.model.DeviceStartResult;
import com.bookfriend.gateway.auth.service.AuthRateLimiter;
import com.bookfriend.gateway.auth.service.DeviceCodeService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Device pairing endpoints: client starts, signed-in reader approves, client polls for tokens. */
@RestController
@RequestMapping("/api/auth/device")
@Tag(name = "Device Auth", description = "设备码配对：发起/确认/换取令牌")
public class DeviceAuthController {

    private final DeviceCodeService deviceCodeService;
    private final AuthRateLimiter rateLimiter;

    public DeviceAuthController(DeviceCodeService deviceCodeService, AuthRateLimiter rateLimiter) {
        this.deviceCodeService = deviceCodeService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/start")
    public DeviceStartResult start(@Valid @RequestBody DeviceStartRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkDeviceStart(httpRequest.getRemoteAddr());
        return deviceCodeService.start(request.clientName());
    }

    @PostMapping("/approve")
    public ApproveResponse approve(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody DeviceApproveRequest request,
            HttpServletRequest httpRequest) {
        rateLimiter.checkDeviceApprove(httpRequest.getRemoteAddr());
        deviceCodeService.approve(principal.userId(), request.userCode());
        return new ApproveResponse("APPROVED");
    }

    @PostMapping("/token")
    public AuthController.SessionView token(
            @Valid @RequestBody DeviceTokenRequest request, HttpServletRequest httpRequest) {
        rateLimiter.checkDeviceToken(httpRequest.getRemoteAddr());
        return AuthController.SessionView.from(deviceCodeService.pollToken(request.deviceCode()));
    }

    public record DeviceStartRequest(
            @NotBlank @Size(max = 64) String clientName) {}

    public record DeviceApproveRequest(
            @NotBlank @Size(max = 16) String userCode) {}

    public record DeviceTokenRequest(
            @NotBlank @Size(max = 128) String deviceCode) {}

    public record ApproveResponse(String status) {}
}
