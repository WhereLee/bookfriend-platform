package com.bookfriend.foundation.account.service;

import com.bookfriend.foundation.account.domain.Role;
import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.domain.UserStatus;
import com.bookfriend.foundation.account.persistence.UserMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_]{3,32}$");
    private static final int PASSWORD_MIN = 10;
    private static final int PASSWORD_MAX = 72;

    private final UserMapper users;
    private final RefreshTokenService refreshTokens;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    public AccountService(UserMapper users, RefreshTokenService refreshTokens,
                          PasswordEncoder passwordEncoder, Clock clock) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
    }

    @Transactional
    public User register(String rawUsername, String rawPassword, String rawDisplayName) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        if (!USERNAME.matcher(username).matches()) {
            throw new AccountExceptions.WeakPasswordException("用户名需为 3-32 位字母、数字或下划线");
        }
        validatePassword(rawPassword);
        String displayName = rawDisplayName == null || rawDisplayName.isBlank()
                ? username : rawDisplayName.trim();
        insert(username, rawPassword, displayName, Role.USER, false);
        return users.findByUsername(username);
    }

    @Transactional
    public User registerBootstrapAdmin(String rawUsername, String rawPassword) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        if (!USERNAME.matcher(username).matches()) {
            throw new AccountExceptions.WeakPasswordException("管理员用户名不合法");
        }
        validatePassword(rawPassword);
        insert(username, rawPassword, username, Role.ADMIN, true);
        return users.findByUsername(username);
    }

    public User authenticate(String rawUsername, String rawPassword) {
        String username = rawUsername == null ? "" : rawUsername.trim();
        User user = users.findByUsername(username);
        if (user == null || user.status() != UserStatus.ACTIVE
                || !passwordEncoder.matches(rawPassword == null ? "" : rawPassword, user.passwordHash())) {
            throw new AccountExceptions.InvalidCredentialsException();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        users.touchLastLogin(user.id(), now);
        return users.findById(user.id());
    }

    @Transactional
    public void changePassword(long userId, String currentPassword, String newPassword) {
        User user = users.findById(userId);
        if (user == null || !passwordEncoder.matches(
                currentPassword == null ? "" : currentPassword, user.passwordHash())) {
            throw new AccountExceptions.InvalidCredentialsException();
        }
        validatePassword(newPassword);
        if (passwordEncoder.matches(newPassword, user.passwordHash())) {
            throw new AccountExceptions.WeakPasswordException("新密码不能与当前密码相同");
        }
        users.updatePassword(userId, passwordEncoder.encode(newPassword), false, LocalDateTime.now(clock));
        refreshTokens.revokeAll(userId);
    }

    public Optional<User> findById(long userId) {
        return Optional.ofNullable(users.findById(userId));
    }

    @Transactional
    public void logout(long userId) {
        refreshTokens.revokeAll(userId);
        users.incrementTokenVersion(userId, LocalDateTime.now(clock));
    }

    public boolean anyAdminExists() {
        return users.countAdmins() > 0;
    }

    private void insert(String username, String rawPassword, String displayName,
                        Role role, boolean mustChangePassword) {
        try {
            users.insert(username, passwordEncoder.encode(rawPassword), displayName,
                    role.name(), UserStatus.ACTIVE.name(), mustChangePassword, LocalDateTime.now(clock));
        } catch (DuplicateKeyException error) {
            throw new AccountExceptions.AccountConflictException("用户名已存在");
        }
    }

    public static void validatePassword(String password) {
        if (password == null || password.length() < PASSWORD_MIN || password.length() > PASSWORD_MAX) {
            throw new AccountExceptions.WeakPasswordException(
                    "密码长度需在 " + PASSWORD_MIN + "-" + PASSWORD_MAX + " 之间");
        }
        boolean letter = password.chars().anyMatch(Character::isLetter);
        boolean digit = password.chars().anyMatch(Character::isDigit);
        if (!letter || !digit) {
            throw new AccountExceptions.WeakPasswordException("密码需同时包含字母和数字");
        }
    }
}
