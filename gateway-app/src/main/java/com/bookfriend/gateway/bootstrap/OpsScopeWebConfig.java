package com.bookfriend.gateway.bootstrap;

import com.bookfriend.gateway.auth.security.OpsAuditorReadOnlyInterceptor;
import com.bookfriend.gateway.port.OpsScopeGuard;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Registers the auditor read-only guard for all ops endpoints (D1). */
@Configuration
public class OpsScopeWebConfig implements WebMvcConfigurer {

    private final OpsScopeGuard opsScope;

    public OpsScopeWebConfig(OpsScopeGuard opsScope) {
        this.opsScope = opsScope;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new OpsAuditorReadOnlyInterceptor(opsScope)).addPathPatterns("/api/ops/**");
    }
}
