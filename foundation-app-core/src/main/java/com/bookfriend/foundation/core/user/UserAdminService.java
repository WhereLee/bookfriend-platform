package com.bookfriend.foundation.core.user;

import com.bookfriend.foundation.account.domain.Role;
import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.domain.UserStatus;
import com.bookfriend.foundation.account.persistence.UserMapper;
import com.bookfriend.foundation.account.service.AccountExceptions;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.account.service.RefreshTokenService;
import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.core.auth.TokenVersionService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserAdminService {

    private static final int MAX_PAGE_SIZE = 100;

    private final UserMapper users;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokens;
    private final TokenVersionService tokenVersions;
    private final AuditService audit;
    private final Clock clock;

    public UserAdminService(UserMapper users, PasswordEncoder passwordEncoder,
                            RefreshTokenService refreshTokens, TokenVersionService tokenVersions,
                            AuditService audit, Clock clock) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.refreshTokens = refreshTokens;
        this.tokenVersions = tokenVersions;
        this.audit = audit;
        this.clock = clock;
    }

    public UserPage search(String username, String role, String status, int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        String normalizedUsername = username == null || username.isBlank() ? null : username.trim();
        String normalizedRole = normalizeRole(role);
        String normalizedStatus = normalizeStatus(status);
        long total = users.countAdmin(normalizedUsername, normalizedRole, normalizedStatus);
        List<User> items = users.searchAdmin(normalizedUsername, normalizedRole, normalizedStatus,
                size, (long) page * size);
        return new UserPage(items, page, size, total);
    }

    public User get(long id) {
        User user = users.findById(id);
        if (user == null) {
            throw new AccountExceptions.UserNotFoundException();
        }
        return user;
    }

    @Transactional
    public User update(long actorId, long id, String displayName, String role, String status) {
        List<User> activeAdmins = users.lockActiveAdmins();
        boolean actorActiveAdmin = activeAdmins.stream().anyMatch(user -> user.id() == actorId);
        if (!actorActiveAdmin) {
            throw new AccountExceptions.AccountConflictException("当前管理员已失效");
        }
        User target = get(id);
        if (displayName == null && role == null && status == null) {
            throw new IllegalArgumentException("没有可更新字段");
        }
        String nextDisplayName = target.displayName();
        if (displayName != null) {
            if (displayName.isBlank() || displayName.length() > 64) {
                throw new IllegalArgumentException("显示名不合法");
            }
            nextDisplayName = displayName.trim();
        }
        Role nextRole = role == null ? target.role() : parseRole(role);
        UserStatus nextStatus = status == null ? target.status() : parseStatus(status);
        boolean roleChanged = nextRole != target.role();
        boolean statusChanged = nextStatus != target.status();
        if (actorId == id && (roleChanged || statusChanged)) {
            throw new AccountExceptions.AccountConflictException("不能修改自己的角色或状态");
        }
        boolean removesActiveAdmin = target.role() == Role.ADMIN
                && target.status() == UserStatus.ACTIVE
                && (nextRole != Role.ADMIN || nextStatus != UserStatus.ACTIVE);
        if (removesActiveAdmin && activeAdmins.size() <= 1) {
            throw new AccountExceptions.AccountConflictException("不能禁用或降级最后一个管理员");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        users.updateAdmin(id, nextDisplayName, nextRole.name(), nextStatus.name(), now);
        if (roleChanged || statusChanged) {
            users.incrementTokenVersion(id, now);
            refreshTokens.revokeAll(id);
            afterCommit(() -> tokenVersions.invalidate(id));
            audit.append("ADMIN", actorId, "USER_ROLE_STATUS_CHANGE", "user", id,
                    "{\"role\":\"" + nextRole.name() + "\",\"status\":\""
                            + nextStatus.name() + "\"}");
        }
        return get(id);
    }

    @Transactional
    public void resetPassword(long actorId, long id, String newPassword) {
        List<User> activeAdmins = users.lockActiveAdmins();
        if (activeAdmins.stream().noneMatch(user -> user.id() == actorId)) {
            throw new AccountExceptions.AccountConflictException("当前管理员已失效");
        }
        User target = get(id);
        if (actorId == id) {
            throw new AccountExceptions.AccountConflictException("请使用修改密码接口修改本人密码");
        }
        AccountService.validatePassword(newPassword);
        LocalDateTime now = LocalDateTime.now(clock);
        users.updatePassword(target.id(), passwordEncoder.encode(newPassword), true, now);
        refreshTokens.revokeAll(target.id());
        afterCommit(() -> tokenVersions.invalidate(target.id()));
        audit.append("ADMIN", actorId, "USER_PASSWORD_RESET", "user", id, "{}");
    }

    private static void afterCommit(Runnable action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    action.run();
                                }
                            });
        } else {
            action.run();
        }
    }

    private static String normalizeRole(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseRole(raw).name();
    }

    private static Role parseRole(String raw) {
        try {
            return Role.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("非法角色: " + raw);
        }
    }

    private static String normalizeStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseStatus(raw).name();
    }

    private static UserStatus parseStatus(String raw) {
        try {
            return UserStatus.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("非法用户状态: " + raw);
        }
    }

    public record UserPage(List<User> items, int page, int size, long total) {
        public int totalPages() {
            return total == 0 ? 0 : (int) ((total + size - 1) / size);
        }

        public boolean hasNext() {
            return (long) (page + 1) * size < total;
        }
    }
}
