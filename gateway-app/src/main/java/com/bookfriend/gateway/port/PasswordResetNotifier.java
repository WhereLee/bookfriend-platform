package com.bookfriend.gateway.port;

/** Port: delivers a password-reset verification code through the configured outbound channel. */
public interface PasswordResetNotifier {

    void sendResetCode(String email, String code, int ttlMinutes);
}
