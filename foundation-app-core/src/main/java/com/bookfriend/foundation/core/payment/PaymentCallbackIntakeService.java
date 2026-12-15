package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.callback.PaymentCallbackExceptions;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxEntry;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxService;
import com.bookfriend.foundation.payment.callback.PaymentCallbackNonceService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.util.Locale;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PaymentCallbackIntakeService {

    private static final String METHOD = "POST";
    private static final int MAX_PAYMENT_NO_LENGTH = 64;
    private static final int MAX_EXTERNAL_TXN_ID_LENGTH = 128;
    private static final int MAX_REASON_LENGTH = 500;

    private final MockPaymentCallbackVerifier verifier;
    private final PaymentCallbackNonceService nonces;
    private final PaymentCallbackInboxService inbox;
    private final JsonMapper json;

    public PaymentCallbackIntakeService(MockPaymentCallbackVerifier verifier,
                                        PaymentCallbackNonceService nonces,
                                        PaymentCallbackInboxService inbox, JsonMapper json) {
        this.verifier = verifier;
        this.nonces = nonces;
        this.inbox = inbox;
        this.json = json;
    }

    public CallbackAcceptResponse accept(String timestamp, String nonce, String signature,
                                         byte[] body) {
        byte[] payload = body == null ? new byte[0] : body;
        verifier.verify(METHOD, PaymentChannelProtocol.CALLBACK_PATH, timestamp, nonce, payload,
                signature);
        long timestampEpochSeconds = parseTimestamp(timestamp);
        consumeNonce(nonce, timestampEpochSeconds);
        CallbackPayload parsed = parse(payload);
        PaymentCallbackInboxEntry entry = new PaymentCallbackInboxEntry(parsed.paymentNo(),
                parsed.externalTxnId(), parsed.amountCents(), parsed.status(), parsed.reason(),
                payload, signature, timestampEpochSeconds, nonce,
                PaymentChannelProtocol.sha256Hex(payload));
        PaymentCallbackInboxService.InboxAcceptResult result = store(entry);
        return new CallbackAcceptResponse(true, result.duplicate(), result.status(),
                result.callbackId());
    }

    private void consumeNonce(String nonce, long timestampEpochSeconds) {
        try {
            nonces.consume(nonce, timestampEpochSeconds);
        } catch (DuplicateKeyException duplicate) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调 nonce 重放");
        } catch (DataAccessException | TransactionException error) {
            if (isStorageUnavailable(error)) {
                throw new PaymentCallbackExceptions.CallbackStorageUnavailableException(
                        "回调 nonce 存储暂不可用");
            }
            if (error instanceof DataIntegrityViolationException) {
                throw new PaymentExceptions.InvalidCallbackSignatureException("回调 nonce 不合法");
            }
            throw error;
        }
    }

    private PaymentCallbackInboxService.InboxAcceptResult store(PaymentCallbackInboxEntry entry) {
        try {
            return inbox.accept(entry);
        } catch (DuplicateKeyException duplicate) {
            throw new PaymentCallbackExceptions.CallbackConflictException(
                    "回调记录并发冲突，请重试");
        } catch (DataAccessException | TransactionException error) {
            if (isStorageUnavailable(error)) {
                throw new PaymentCallbackExceptions.CallbackStorageUnavailableException(
                        "回调入箱存储暂不可用");
            }
            if (error instanceof DataIntegrityViolationException) {
                throw new IllegalArgumentException("回调数据不合法");
            }
            throw error;
        }
    }

    private static boolean isStorageUnavailable(RuntimeException error) {
        return error instanceof DataAccessResourceFailureException
                || error instanceof TransientDataAccessException
                || error instanceof InvalidDataAccessResourceUsageException
                || error instanceof TransactionException;
    }

    private static long parseTimestamp(String timestamp) {
        try {
            return Long.parseLong(timestamp.trim());
        } catch (RuntimeException error) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调时间戳不合法");
        }
    }

    private CallbackPayload parse(byte[] payload) {
        JsonNode root;
        try {
            root = json.readTree(payload);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("回调负载不合法");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("回调负载不合法");
        }
        String paymentNo = requiredText(root, "paymentNo", "回调缺少支付单号",
                "回调支付单号过长", MAX_PAYMENT_NO_LENGTH);
        String externalTxnId = requiredText(root, "externalTxnId", "回调缺少渠道流水号",
                "回调渠道流水号过长", MAX_EXTERNAL_TXN_ID_LENGTH);
        JsonNode amountNode = root.get("amountCents");
        if (amountNode == null || amountNode.isNull() || !amountNode.isIntegralNumber()) {
            throw new IllegalArgumentException("回调金额不合法");
        }
        long amountCents = amountNode.asLong();
        if (amountCents <= 0) {
            throw new IllegalArgumentException("回调金额必须为正数");
        }
        String rawStatus = optionalText(root, "status");
        String status = rawStatus == null ? "" : rawStatus.trim().toUpperCase(Locale.ROOT);
        if (!"SUCCESS".equals(status) && !"FAILED".equals(status)) {
            throw new IllegalArgumentException("非法回调的状态: " + rawStatus);
        }
        String reason = optionalText(root, "reason");
        if (reason != null) {
            reason = reason.trim();
            if (reason.isEmpty()) {
                reason = null;
            } else if (reason.length() > MAX_REASON_LENGTH) {
                reason = reason.substring(0, MAX_REASON_LENGTH);
            }
        }
        return new CallbackPayload(paymentNo, externalTxnId, amountCents, status, reason);
    }

    private static String requiredText(JsonNode root, String field, String missingMessage,
                                       String tooLongMessage, int maxLength) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            throw new IllegalArgumentException(missingMessage);
        }
        if (!node.isString()) {
            throw new IllegalArgumentException("回调字段类型不合法: " + field);
        }
        String value = node.asString().trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException(missingMessage);
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(tooLongMessage);
        }
        return value;
    }

    private static String optionalText(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new IllegalArgumentException("回调字段类型不合法: " + field);
        }
        return node.asString();
    }

    public record CallbackAcceptResponse(boolean accepted, boolean duplicate, String status,
                                         long callbackId) {
    }

    private record CallbackPayload(String paymentNo, String externalTxnId, long amountCents,
                                   String status, String reason) {
    }
}
