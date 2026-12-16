package com.bookfriend.foundation.core.web;

import com.bookfriend.foundation.account.service.AccountExceptions;
import com.bookfriend.foundation.catalog.service.CatalogExceptions;
import com.bookfriend.foundation.common.ApiError;
import com.bookfriend.foundation.common.ErrorCode;
import com.bookfriend.foundation.flashsale.service.FlashSaleExceptions;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.payment.callback.PaymentCallbackExceptions;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.quota.service.QuotaExceptions;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(AccountExceptions.AccountConflictException.class)
    public ResponseEntity<ApiError> conflict(AccountExceptions.AccountConflictException error,
                                             HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.USERNAME_TAKEN, "用户名已存在", error.getMessage(), request);
    }

    @ExceptionHandler(AccountExceptions.InvalidCredentialsException.class)
    public ResponseEntity<ApiError> invalidCredentials(AccountExceptions.InvalidCredentialsException error,
                                                       HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, ErrorCode.AUTH_FAILED, "认证失败", error.getMessage(), request);
    }

    @ExceptionHandler(AccountExceptions.LoginRateLimitedException.class)
    public ResponseEntity<ApiError> loginRateLimited(AccountExceptions.LoginRateLimitedException error,
                                                     HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(error.retryAfterSeconds()))
                .body(new ApiError(ErrorCode.RATE_LIMITED.name(), "登录尝试过于频繁", error.getMessage(),
                        requestId(request)));
    }

    @ExceptionHandler(AccountExceptions.UserNotFoundException.class)
    public ResponseEntity<ApiError> userNotFound(AccountExceptions.UserNotFoundException error,
                                                 HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "用户不存在", error.getMessage(), request);
    }

    @ExceptionHandler(AccountExceptions.TokenReuseException.class)
    public ResponseEntity<ApiError> tokenReuse(AccountExceptions.TokenReuseException error,
                                               HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, ErrorCode.TOKEN_REUSE, "刷新令牌失效", error.getMessage(), request);
    }

    @ExceptionHandler(AccountExceptions.WeakPasswordException.class)
    public ResponseEntity<ApiError> weakPassword(AccountExceptions.WeakPasswordException error,
                                                 HttpServletRequest request) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, ErrorCode.VALIDATION_FAILED, "输入不合法",
                error.getMessage(), request);
    }

    @ExceptionHandler(AccountExceptions.RegistrationClosedException.class)
    public ResponseEntity<ApiError> registrationClosed(AccountExceptions.RegistrationClosedException error,
                                                       HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, ErrorCode.REGISTRATION_CLOSED, "注册已关闭",
                error.getMessage(), request);
    }

    @ExceptionHandler(CatalogExceptions.BookNotFoundException.class)
    public ResponseEntity<ApiError> bookNotFound(CatalogExceptions.BookNotFoundException error,
                                                 HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "书不存在", error.getMessage(), request);
    }

    @ExceptionHandler(CatalogExceptions.InvalidUploadException.class)
    public ResponseEntity<ApiError> invalidUpload(CatalogExceptions.InvalidUploadException error,
                                                  HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, "上传不合法", error.getMessage(), request);
    }

    @ExceptionHandler(CatalogExceptions.UploadTooLargeException.class)
    public ResponseEntity<ApiError> uploadTooLarge(CatalogExceptions.UploadTooLargeException error,
                                                   HttpServletRequest request) {
        return error(HttpStatus.PAYLOAD_TOO_LARGE, ErrorCode.UPLOAD_TOO_LARGE, "文件过大",
                error.getMessage(), request);
    }

    @ExceptionHandler(CatalogExceptions.ProductNotFoundException.class)
    public ResponseEntity<ApiError> productNotFound(CatalogExceptions.ProductNotFoundException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "商品不存在", error.getMessage(), request);
    }

    @ExceptionHandler(CatalogExceptions.ProductConflictException.class)
    public ResponseEntity<ApiError> productConflict(CatalogExceptions.ProductConflictException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.STATE_CONFLICT, "商品冲突", error.getMessage(), request);
    }

    @ExceptionHandler(CatalogExceptions.SessionOwnerConflictException.class)
    public ResponseEntity<ApiError> sessionOwnerConflict(CatalogExceptions.SessionOwnerConflictException error,
                                                         HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.STATE_CONFLICT, "会话冲突", error.getMessage(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> invalidBody(MethodArgumentNotValidException error,
                                                HttpServletRequest request) {
        String detail = error.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(field -> field.getField() + " " + field.getDefaultMessage())
                .orElse("请求体不合法");
        return error(HttpStatus.UNPROCESSABLE_ENTITY, ErrorCode.VALIDATION_FAILED, "输入不合法", detail, request);
    }

    @ExceptionHandler(OrderExceptions.OrderNotFoundException.class)
    public ResponseEntity<ApiError> orderNotFound(OrderExceptions.OrderNotFoundException error,
                                                  HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "订单不存在", error.getMessage(), request);
    }

    @ExceptionHandler({OrderExceptions.OrderStateConflictException.class,
            OrderExceptions.ProductUnavailableException.class,
            PaymentExceptions.PaymentConflictException.class,
            PaymentExceptions.RefundNotAllowedException.class})
    public ResponseEntity<ApiError> orderConflict(RuntimeException error, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.STATE_CONFLICT, "状态冲突", error.getMessage(), request);
    }

    @ExceptionHandler(PaymentExceptions.PaymentNotFoundException.class)
    public ResponseEntity<ApiError> paymentNotFound(PaymentExceptions.PaymentNotFoundException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "支付单不存在", error.getMessage(), request);
    }

    @ExceptionHandler(PaymentExceptions.RefundNotFoundException.class)
    public ResponseEntity<ApiError> refundNotFound(PaymentExceptions.RefundNotFoundException error,
                                                   HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "退款记录不存在", error.getMessage(), request);
    }

    @ExceptionHandler(QuotaExceptions.PricingRuleNotFoundException.class)
    public ResponseEntity<ApiError> pricingNotFound(QuotaExceptions.PricingRuleNotFoundException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "定价规则不存在", error.getMessage(), request);
    }

    @ExceptionHandler(PaymentExceptions.InvalidCallbackSignatureException.class)
    public ResponseEntity<ApiError> invalidCallbackSignature(
            PaymentExceptions.InvalidCallbackSignatureException error, HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, ErrorCode.UNAUTHORIZED, "回调签名校验失败",
                error.getMessage(), request);
    }

    @ExceptionHandler(PaymentCallbackExceptions.CallbackStorageUnavailableException.class)
    public ResponseEntity<ApiError> callbackStorageUnavailable(
            PaymentCallbackExceptions.CallbackStorageUnavailableException error,
            HttpServletRequest request) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.UNAVAILABLE, "回调存储暂不可用",
                error.getMessage(), request);
    }

    @ExceptionHandler(PaymentExceptions.PaymentChannelUnavailableException.class)
    public ResponseEntity<ApiError> paymentChannelUnavailable(
            PaymentExceptions.PaymentChannelUnavailableException error,
            HttpServletRequest request) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.UNAVAILABLE, "支付渠道暂不可用",
                error.getMessage(), request);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    public ResponseEntity<ApiError> storageUnavailable(DataAccessException error,
                                                       HttpServletRequest request) {
        log.warn("storage unavailable request_id={} error={}", requestId(request),
                error.getClass().getSimpleName());
        return error(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.UNAVAILABLE, "存储暂不可用",
                "请稍后重试", request);
    }

    @ExceptionHandler(WalletExceptions.InsufficientCreditsException.class)
    public ResponseEntity<ApiError> insufficientCredits(WalletExceptions.InsufficientCreditsException error,
                                                        HttpServletRequest request) {
        return error(HttpStatus.PAYMENT_REQUIRED, ErrorCode.INSUFFICIENT_CREDITS, "额度不足",
                error.getMessage(), request);
    }

    @ExceptionHandler(WalletExceptions.RefundLotUsedException.class)
    public ResponseEntity<ApiError> refundLotUsed(WalletExceptions.RefundLotUsedException error,
                                                  HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.REFUND_LOT_USED, "退款被拒绝", error.getMessage(), request);
    }

    @ExceptionHandler(WalletExceptions.RefundInsufficientAvailableException.class)
    public ResponseEntity<ApiError> refundInsufficient(
            WalletExceptions.RefundInsufficientAvailableException error, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.REFUND_INSUFFICIENT_AVAILABLE, "退款被拒绝",
                error.getMessage(), request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> illegalArgument(IllegalArgumentException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, "请求不合法", error.getMessage(), request);
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiError> missingPart(MissingServletRequestPartException error,
                                                HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, "缺少上传文件",
                error.getMessage(), request);
    }

    @ExceptionHandler(FlashSaleExceptions.ActivityNotFoundException.class)
    public ResponseEntity<ApiError> activityNotFound(FlashSaleExceptions.ActivityNotFoundException error,
                                                     HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "活动不存在", error.getMessage(), request);
    }

    @ExceptionHandler(FlashSaleExceptions.ActivityNotActiveException.class)
    public ResponseEntity<ApiError> activityNotActive(FlashSaleExceptions.ActivityNotActiveException error,
                                                      HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.NOT_ACTIVE, "活动未开始或已结束",
                error.getMessage(), request);
    }

    @ExceptionHandler(FlashSaleExceptions.SoldOutException.class)
    public ResponseEntity<ApiError> soldOut(FlashSaleExceptions.SoldOutException error,
                                            HttpServletRequest request) {
        return error(HttpStatus.TOO_MANY_REQUESTS, ErrorCode.SOLD_OUT, "已售罄",
                error.getMessage(), request);
    }

    @ExceptionHandler(FlashSaleExceptions.LimitReachedException.class)
    public ResponseEntity<ApiError> limitReached(FlashSaleExceptions.LimitReachedException error,
                                                 HttpServletRequest request) {
        return error(HttpStatus.TOO_MANY_REQUESTS, ErrorCode.LIMIT_REACHED, "已达限购",
                error.getMessage(), request);
    }

    @ExceptionHandler(FlashSaleExceptions.InvalidActivityException.class)
    public ResponseEntity<ApiError> invalidActivity(FlashSaleExceptions.InvalidActivityException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, ErrorCode.VALIDATION_FAILED, "活动参数不合法",
                error.getMessage(), request);
    }

    @ExceptionHandler(QuotaExceptions.QuotaConflictException.class)
    public ResponseEntity<ApiError> quotaConflict(QuotaExceptions.QuotaConflictException error,
                                                 HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.STATE_CONFLICT, "幂等键冲突", error.getMessage(), request);
    }

    @ExceptionHandler(QuotaExceptions.UnbilledOutstandingException.class)
    public ResponseEntity<ApiError> unbilledOutstanding(
            QuotaExceptions.UnbilledOutstandingException error, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.STATE_CONFLICT, "未结清超额用量",
                error.getMessage(), request);
    }

    @ExceptionHandler(QuotaExceptions.CreditLimitExceededException.class)
    public ResponseEntity<ApiError> creditLimitExceeded(
            QuotaExceptions.CreditLimitExceededException error, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.CREDIT_LIMIT_EXCEEDED, "授信额度超限",
                error.getMessage(), request);
    }

    @ExceptionHandler(QuotaExceptions.ReservationNotFoundException.class)
    public ResponseEntity<ApiError> reservationNotFound(QuotaExceptions.ReservationNotFoundException error,
                                                        HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "预留不存在", error.getMessage(), request);
    }

    @ExceptionHandler(QuotaExceptions.QuotaValidationException.class)
    public ResponseEntity<ApiError> quotaValidation(QuotaExceptions.QuotaValidationException error,
                                                    HttpServletRequest request) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, ErrorCode.VALIDATION_FAILED, "额度请求不合法",
                error.getMessage(), request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiError> dataConflict(DataIntegrityViolationException error,
                                                 HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, ErrorCode.STATE_CONFLICT, "数据冲突", "请求与现有数据冲突",
                request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> invalidRequest(Exception error, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, ErrorCode.BAD_REQUEST, "请求不合法", "请求格式或参数不合法",
                request);
    }

    @ExceptionHandler(jakarta.validation.ConstraintViolationException.class)
    public ResponseEntity<ApiError> constraintViolation(
            jakarta.validation.ConstraintViolationException error, HttpServletRequest request) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, ErrorCode.VALIDATION_FAILED, "请求不合法",
                error.getMessage(), request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception error, HttpServletRequest request) {
        String requestId = requestId(request);
        log.error("unhandled error request_id={}", requestId, error);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ApiError(ErrorCode.INTERNAL.name(), "服务内部错误", "", requestId));
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, ErrorCode code, String message,
                                                 String detail, HttpServletRequest request) {
        return ResponseEntity.status(status)
                .body(new ApiError(code.name(), message, detail, requestId(request)));
    }

    private static String requestId(HttpServletRequest request) {
        String header = request.getHeader("X-Request-Id");
        return header == null || header.isBlank() ? UUID.randomUUID().toString() : header;
    }
}
