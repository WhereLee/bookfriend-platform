package com.bookfriend.foundation.common;

public record ApiError(String code, String message, String detail, String requestId) {

    public static ApiError of(ErrorCode code, String detail, String requestId) {
        return new ApiError(code.name(), code.name(), detail, requestId);
    }
}
