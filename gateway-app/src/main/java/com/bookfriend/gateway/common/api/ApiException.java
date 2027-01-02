package com.bookfriend.gateway.common.api;

/** Domain/API exception carrying a stable {@link ErrorCode}. */
public class ApiException extends RuntimeException {

    private final ErrorCode errorCode;
    private final Integer retryAfterSeconds;
    private final String rateLimitScope;

    public ApiException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage(), null, null, null);
    }

    public ApiException(ErrorCode errorCode, String message) {
        this(errorCode, message, null, null, null);
    }

    public ApiException(ErrorCode errorCode, String message, Throwable cause) {
        this(errorCode, message, cause, null, null);
    }

    private ApiException(
            ErrorCode errorCode, String message, Throwable cause, Integer retryAfterSeconds, String rateLimitScope) {
        super(message == null || message.isBlank() ? errorCode.defaultMessage() : message, cause);
        this.errorCode = errorCode;
        this.retryAfterSeconds = retryAfterSeconds;
        this.rateLimitScope = rateLimitScope;
    }

    /** Returns a copy of this exception that asks clients to retry after {@code seconds}. */
    public ApiException withRetryAfter(int seconds) {
        return new ApiException(errorCode, getMessage(), getCause(), Math.max(1, seconds), rateLimitScope);
    }

    /** MONEY-15: returns a copy carrying the rate-limit scope (rpm/concurrency/tpm). */
    public ApiException withRateLimitScope(String scope) {
        return new ApiException(errorCode, getMessage(), getCause(), retryAfterSeconds, scope);
    }

    public String rateLimitScope() {
        return rateLimitScope;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
