package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.port.OpsScopeGuard;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/** D1: reads {@code users.ops_scope} for the authenticated OPS principal (least privilege). */
@Service("opsScope")
public class OpsScopeService implements OpsScopeGuard {

    private final UserMapper userMapper;

    public OpsScopeService(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Override
    public boolean hasAny(String... scopes) {
        String scope = currentScope();
        if (scope == null) {
            return false;
        }
        for (String candidate : scopes) {
            if (candidate != null && candidate.equalsIgnoreCase(scope)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void requireAny(String... scopes) {
        if (!hasAny(scopes)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "当前运营角色无权执行该操作");
        }
    }

    @Override
    public String currentScope() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            return null;
        }
        UserRow user = userMapper.selectById(principal.userId());
        if (user == null || !"OPS".equals(user.getRole()) || !"ACTIVE".equals(user.getStatus())) {
            return null;
        }
        String scope = user.getOpsScope();
        return scope == null || scope.isBlank() ? "ADMIN" : scope;
    }
}
