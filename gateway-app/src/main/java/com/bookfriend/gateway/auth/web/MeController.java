package com.bookfriend.gateway.auth.web;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Returns the authenticated caller identified by the access token. */
@RestController
@RequestMapping("/api")
@Tag(name = "Auth")
public class MeController {

    @GetMapping("/me")
    public MeView me(@AuthenticationPrincipal AuthPrincipal principal) {
        return new MeView(principal.userId(), principal.email(), principal.role(), principal.tokenType());
    }

    public record MeView(long id, String email, String role, String tokenType) {}
}
