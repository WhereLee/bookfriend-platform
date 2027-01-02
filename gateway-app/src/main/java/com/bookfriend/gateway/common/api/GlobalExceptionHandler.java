package com.bookfriend.gateway.common.api;

import com.bookfriend.gateway.common.trace.TraceContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.List;
import java.util.stream.Collectors;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps every exception to the unified error envelope ({@code /api/*}) or the OpenAI-compatible
 * envelope ({@code /v1/*}); never leaks stack traces or internals.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ErrorActionProvider errorActionProvider;

    /** Kept for lightweight unit tests that exercise envelope formatting without the catalog. */
    public GlobalExceptionHandler() {
        this(null);
    }

    @Autowired
    public GlobalExceptionHandler(ErrorActionProvider errorActionProvider) {
        this.errorActionProvider = errorActionProvider;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Object> handleApiException(ApiException ex, HttpServletRequest request) {
        ErrorCode code = ex.errorCode();
        logByStatus(code, ex.getMessage());
        List<ErrorAction> actions = actionsFor(code);
        Integer retryAfterSeconds =
                ex.retryAfterSeconds() != null ? ex.retryAfterSeconds() : (code == ErrorCode.RATE_LIMITED ? 1 : null);
        ResponseEntity<Object> response = response(request, code, ex.getMessage(), retryAfterSeconds, actions);
        if (ex.rateLimitScope() == null || ex.rateLimitScope().isBlank()) {
            return response;
        }
        // MONEY-15: machine-readable 429 scope alongside Retry-After (rpm / concurrency / tpm).
        return ResponseEntity.status(response.getStatusCode())
                .headers(headers -> {
                    headers.putAll(response.getHeaders());
                    headers.set("X-RateLimit-Scope", ex.rateLimitScope());
                })
                .body(response.getBody());
    }

    private List<ErrorAction> actionsFor(ErrorCode code) {
        if (code != ErrorCode.INSUFFICIENT_BALANCE || errorActionProvider == null) {
            return null;
        }
        List<ErrorAction> actions = errorActionProvider.insufficientBalanceActionsForCurrentUser();
        return actions.isEmpty() ? null : actions;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> handleBodyValidation(MethodArgumentNotValidException ex, HttpServletRequest request) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        String message = detail.isBlank() ? ErrorCode.INVALID_REQUEST.defaultMessage() : detail;
        logByStatus(ErrorCode.INVALID_REQUEST, message);
        return response(request, ErrorCode.INVALID_REQUEST, message, null, null);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Object> handleMethodValidation(
            HandlerMethodValidationException ex, HttpServletRequest request) {
        logByStatus(ErrorCode.INVALID_REQUEST, "method validation failed");
        return response(request, ErrorCode.INVALID_REQUEST, ErrorCode.INVALID_REQUEST.defaultMessage(), null, null);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> handleConstraintViolation(
            ConstraintViolationException ex, HttpServletRequest request) {
        String detail = ex.getConstraintViolations().stream()
                .map(violation -> violation.getPropertyPath() + ": " + violation.getMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        logByStatus(ErrorCode.INVALID_REQUEST, detail);
        return response(request, ErrorCode.INVALID_REQUEST, ErrorCode.INVALID_REQUEST.defaultMessage(), null, null);
    }

    @ExceptionHandler({
        MissingServletRequestParameterException.class,
        MethodArgumentTypeMismatchException.class,
        HttpMessageNotReadableException.class
    })
    public ResponseEntity<Object> handleBadRequest(Exception ex, HttpServletRequest request) {
        logByStatus(ErrorCode.INVALID_REQUEST, ex.getClass().getSimpleName());
        return response(request, ErrorCode.INVALID_REQUEST, ErrorCode.INVALID_REQUEST.defaultMessage(), null, null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Object> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, HttpServletRequest request) {
        logByStatus(ErrorCode.METHOD_NOT_ALLOWED, ex.getMethod());
        return response(
                request, ErrorCode.METHOD_NOT_ALLOWED, ErrorCode.METHOD_NOT_ALLOWED.defaultMessage(), null, null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Object> handleMediaType(HttpMediaTypeNotSupportedException ex, HttpServletRequest request) {
        logByStatus(ErrorCode.UNSUPPORTED_MEDIA_TYPE, ex.getClass().getSimpleName());
        return response(
                request,
                ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                ErrorCode.UNSUPPORTED_MEDIA_TYPE.defaultMessage(),
                null,
                null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Object> handleNoResource(NoResourceFoundException ex, HttpServletRequest request) {
        logByStatus(ErrorCode.NOT_FOUND, "no resource");
        return response(request, ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.defaultMessage(), null, null);
    }

    /**
     * Method-security denials ({@code @PreAuthorize}) surface here instead of the filter chain, so they
     * must map to the same 403 envelope rather than falling through to the generic 500 handler.
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<Object> handleAccessDenied(
            org.springframework.security.access.AccessDeniedException ex, HttpServletRequest request) {
        logByStatus(ErrorCode.FORBIDDEN, "access denied");
        return response(request, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage(), null, null);
    }

    /** SUP-21: a unique-key race (e.g. two operators creating the same slug) is a 409, not a 500. */
    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    public ResponseEntity<Object> handleDuplicateKey(
            org.springframework.dao.DuplicateKeyException ex, HttpServletRequest request) {
        logByStatus(ErrorCode.CONFLICT, "duplicate key");
        return response(request, ErrorCode.CONFLICT, "资源已存在或状态冲突，请刷新后重试", null, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error(
                "unhandled exception",
                StructuredArguments.kv("event", "unhandled_exception"),
                StructuredArguments.kv("outcome", "failed"),
                ex);
        return response(request, ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage(), null, null);
    }

    private void logByStatus(ErrorCode code, String message) {
        String outcome = "rejected";
        Object event = StructuredArguments.kv("event", "api_error");
        Object codeKv = StructuredArguments.kv("errorCode", code.code());
        Object outcomeKv = StructuredArguments.kv("outcome", outcome);
        if (code.httpStatus().is5xxServerError()) {
            log.error("api request failed: {}", code.code(), event, codeKv, outcomeKv);
        } else {
            log.warn("api request rejected: {} ({})", code.code(), message, event, codeKv, outcomeKv);
        }
    }

    private ResponseEntity<Object> response(
            HttpServletRequest request,
            ErrorCode code,
            String message,
            Integer retryAfterSeconds,
            List<ErrorAction> actions) {
        HttpStatusCode status = HttpStatusCode.valueOf(code.httpStatus().value());
        // Errors are always JSON even when the client asked for text/event-stream on /v1 streaming calls;
        // without an explicit content type Spring would fail negotiation and the error dispatch would 401.
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (retryAfterSeconds != null || code == ErrorCode.RATE_LIMITED) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds == null ? 1 : retryAfterSeconds));
        }
        if (isOpenAiLine(request)) {
            return builder.body(OpenAiErrorResponse.of(code, message, actions, retryAfterSeconds));
        }
        return builder.body(ErrorResponse.of(code, message, TraceContext.currentTraceId(), actions, retryAfterSeconds));
    }

    private boolean isOpenAiLine(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri != null && (uri.equals("/v1") || uri.startsWith("/v1/"));
    }
}
