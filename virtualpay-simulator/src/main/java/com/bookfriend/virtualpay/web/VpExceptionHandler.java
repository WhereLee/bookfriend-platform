package com.bookfriend.virtualpay.web;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps channel business errors to {@code {code, message}} with the declared HTTP status. */
@RestControllerAdvice(basePackageClasses = VpApiController.class)
public class VpExceptionHandler {

    @ExceptionHandler(VpApiException.class)
    public ResponseEntity<Map<String, Object>> handle(VpApiException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.code());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(ex.httpStatus()).body(body);
    }
}
