package com.bookfriend.gateway.auth.security;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsScopeGuard;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/** D1: the {@code AUDITOR} scope is strictly read-only for every {@code /api/ops/**} endpoint. */
public class OpsAuditorReadOnlyInterceptor implements HandlerInterceptor {

    private final OpsScopeGuard opsScope;

    public OpsAuditorReadOnlyInterceptor(OpsScopeGuard opsScope) {
        this.opsScope = opsScope;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String method = request.getMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
            return true;
        }
        if ("AUDITOR".equals(opsScope.currentScope())) {
            throw new ApiException(ErrorCode.FORBIDDEN, "只读运营角色不能执行写操作");
        }
        return true;
    }
}
