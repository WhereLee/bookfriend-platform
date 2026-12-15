package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.core.auth.TokenVersionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/token-version")
public class InternalTokenVersionController {

    private final TokenVersionService versions;

    public InternalTokenVersionController(TokenVersionService versions) {
        this.versions = versions;
    }

    @GetMapping("/{userId}")
    public TokenVersionService.TokenSnapshot get(@PathVariable long userId) {
        return versions.loadAndCache(userId);
    }
}
