package com.bookfriend.gateway.common.api;

import org.springframework.http.HttpStatus;

/**
 * Stable error catalog shared by {@code /api/*} and {@code /v1/*} responses.
 *
 * <p>Codes are API contract: never rename an existing code; add new ones instead.
 */
public enum ErrorCode {
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "请求参数不合法", false, "invalid_request_error"),
    TOKEN_INVALID(HttpStatus.UNAUTHORIZED, "访问令牌无效或已过期", false, "authentication_error"),
    TOKEN_REVOKED(HttpStatus.UNAUTHORIZED, "访问令牌已被吊销", false, "authentication_error"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "邮箱或密码不正确", false, "authentication_error"),
    EMAIL_ALREADY_REGISTERED(HttpStatus.CONFLICT, "该邮箱已注册", false, "invalid_request_error"),
    AUTHORIZATION_PENDING(HttpStatus.PRECONDITION_REQUIRED, "等待用户在浏览器中确认授权", true, "authorization_pending"),
    DEVICE_CODE_INVALID(HttpStatus.BAD_REQUEST, "设备码或配对码无效", false, "invalid_request_error"),
    DEVICE_CODE_EXPIRED(HttpStatus.BAD_REQUEST, "设备码已过期，请重新发起配对", false, "invalid_request_error"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "没有权限执行该操作", false, "permission_error"),
    PASSWORD_CHANGE_REQUIRED(HttpStatus.FORBIDDEN, "请先修改初始密码", false, "permission_error"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "资源不存在", false, "invalid_request_error"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "请求方法不支持", false, "invalid_request_error"),
    CONFLICT(HttpStatus.CONFLICT, "资源状态冲突", false, "invalid_request_error"),
    IDEMPOTENCY_IN_PROGRESS(HttpStatus.CONFLICT, "相同请求正在处理中，请稍后重试", true, "rate_limit_error"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "相同幂等键已用于不同的请求内容", false, "invalid_request_error"),
    SELF_ADJUSTMENT_FORBIDDEN(HttpStatus.CONFLICT, "不能给自己的钱包调账", false, "permission_error"),
    ADJUSTMENT_DAILY_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "今日调账累计金额已超过上限", false, "permission_error"),
    VERSION_CONFLICT(HttpStatus.CONFLICT, "数据已被其他操作修改，请刷新后重试", false, "invalid_request_error"),
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "请求体超过上限", false, "invalid_request_error"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "不支持的请求内容类型", false, "invalid_request_error"),
    INSUFFICIENT_BALANCE(HttpStatus.PAYMENT_REQUIRED, "云端额度不足，请充值后重试", false, "insufficient_quota"),
    MODEL_NOT_ALLOWED(HttpStatus.NOT_FOUND, "当前套餐不可使用该模型", false, "invalid_request_error"),
    MODEL_NOT_FOUND(HttpStatus.NOT_FOUND, "模型不存在", false, "invalid_request_error"),
    PAYMENT_CHANNEL_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "支付渠道暂不可用，请稍后重试", true, "api_error"),
    PAYMENT_CHANNEL_ERROR(HttpStatus.BAD_GATEWAY, "支付渠道返回异常", true, "api_error"),
    PAYMENT_SIGNATURE_INVALID(HttpStatus.UNAUTHORIZED, "回调签名校验失败", false, "authentication_error"),
    PAYMENT_REPLAY_DETECTED(HttpStatus.UNAUTHORIZED, "回调请求被判定为重放", false, "authentication_error"),
    PAYMENT_ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "支付订单不存在", false, "invalid_request_error"),
    PAYMENT_AMOUNT_MISMATCH(HttpStatus.BAD_REQUEST, "支付金额与订单不一致", false, "invalid_request_error"),
    PAYMENT_PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "商品不存在或已下架", false, "invalid_request_error"),
    REFUND_NOT_ALLOWED(HttpStatus.CONFLICT, "当前订单不支持退款", false, "invalid_request_error"),
    REFUND_NOT_ALLOWED_CREDITS_USED(HttpStatus.CONFLICT, "额度已使用或冻结，无法自助退款，请联系运营处理", false, "invalid_request_error"),
    REFUND_EXCEEDS_PAID_AMOUNT(HttpStatus.CONFLICT, "退款金额超过实付金额", false, "invalid_request_error"),
    REFUND_NOT_FOUND(HttpStatus.NOT_FOUND, "退款单不存在", false, "invalid_request_error"),
    ADJUSTMENT_EXCEEDS_AVAILABLE(HttpStatus.CONFLICT, "调减金额超过该桶可用余额（含冻结）", false, "invalid_request_error"),
    RECON_ITEM_NOT_OPEN(HttpStatus.CONFLICT, "该对账差异已处置", false, "invalid_request_error"),
    PRICING_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "模型暂未配置价格", true, "api_error"),
    CONTEXT_WINDOW_EXCEEDED(HttpStatus.BAD_REQUEST, "上下文超过模型窗口", false, "invalid_request_error"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后重试", true, "rate_limit_error"),
    UPSTREAM_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "上游模型响应超时", true, "api_error"),
    UPSTREAM_ERROR(HttpStatus.BAD_GATEWAY, "上游模型服务暂时不可用", true, "api_error"),
    DEPENDENCY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "服务依赖暂时不可用", true, "api_error"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "服务内部错误", false, "api_error");

    private final HttpStatus httpStatus;
    private final String defaultMessage;
    private final boolean retryable;
    private final String openAiType;

    ErrorCode(HttpStatus httpStatus, String defaultMessage, boolean retryable, String openAiType) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
        this.retryable = retryable;
        this.openAiType = openAiType;
    }

    public String code() {
        return name();
    }

    public HttpStatus httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }

    public boolean retryable() {
        return retryable;
    }

    public String openAiType() {
        return openAiType;
    }
}
