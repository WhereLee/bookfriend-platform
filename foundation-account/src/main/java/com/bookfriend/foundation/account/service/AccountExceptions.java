package com.bookfriend.foundation.account.service;

public final class AccountExceptions {

    private AccountExceptions() {
    }

    public static class UserNotFoundException extends RuntimeException {
        public UserNotFoundException() {
            super("用户不存在");
        }
    }

    public static class AccountConflictException extends RuntimeException {
        public AccountConflictException(String message) {
            super(message);
        }
    }

    public static class InvalidCredentialsException extends RuntimeException {
        public InvalidCredentialsException() {
            super("用户名或密码错误");
        }
    }

    public static class WeakPasswordException extends RuntimeException {
        public WeakPasswordException(String message) {
            super(message);
        }
    }

    public static class TokenReuseException extends RuntimeException {
        public TokenReuseException() {
            super("刷新令牌已被使用，已撤销整个令牌族");
        }
    }

    public static class RegistrationClosedException extends RuntimeException {
        public RegistrationClosedException() {
            super("注册已关闭");
        }
    }

    public static class LoginRateLimitedException extends RuntimeException {
        private final long retryAfterSeconds;

        public LoginRateLimitedException(long retryAfterSeconds) {
            super("登录尝试过于频繁，请稍后再试");
            this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
