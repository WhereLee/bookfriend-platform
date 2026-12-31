package com.bookfriend.virtualpay.web;

import org.springframework.http.HttpStatus;

/** Channel-side business error carrying a stable VirtualPay error code. */
public class VpApiException extends RuntimeException {

    private final String code;
    private final HttpStatus httpStatus;

    public VpApiException(String code, HttpStatus httpStatus, String message) {
        super(message);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public String code() {
        return code;
    }

    public HttpStatus httpStatus() {
        return httpStatus;
    }
}
