package com.bookfriend.foundation.account.service;

public final class AccountExceptions {

    private AccountExceptions() {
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
}
