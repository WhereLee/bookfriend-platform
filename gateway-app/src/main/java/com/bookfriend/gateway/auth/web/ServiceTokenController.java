package com.bookfriend.gateway.auth.web;

import com.bookfriend.gateway.auth.service.ServiceTokenService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.tags.Tag;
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

/** Manage the caller's own {@code sk-bf-} service tokens. */
@RestController
@RequestMapping("/api/service-tokens")
@Tag(name = "Service Tokens", description = "服务令牌 sk-bf-* 管理")
public class ServiceTokenController {

    private final ServiceTokenService serviceTokenService;

    public ServiceTokenController(ServiceTokenService serviceTokenService) {
        this.serviceTokenService = serviceTokenService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ServiceTokenService.CreatedServiceToken create(
            @AuthenticationPrincipal AuthPrincipal principal, @Valid @RequestBody CreateServiceTokenRequest request) {
        return serviceTokenService.create(principal.userId(), request.name());
    }

    @GetMapping
    public ServiceTokenList list(@AuthenticationPrincipal AuthPrincipal principal) {
        return new ServiceTokenList(serviceTokenService.list(principal.userId()));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable long id) {
        serviceTokenService.revoke(principal.userId(), id);
    }

    public record CreateServiceTokenRequest(
            @NotBlank @Size(max = 64) String name) {}

    public record ServiceTokenList(List<ServiceTokenService.ServiceTokenView> tokens) {}
}
