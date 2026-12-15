package com.bookfriend.foundation.payment.refund;

import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import java.util.Locale;

public final class RefundChannelOutcomes {

    public static final String OPERATION_CREATE = "CREATE";
    public static final String OPERATION_QUERY = "QUERY";

    public static final String RESULT_SUCCESS = "SUCCESS";
    public static final String RESULT_PROCESSING = "PROCESSING";
    public static final String RESULT_FAILED = "FAILED";
    public static final String RESULT_UNKNOWN = "UNKNOWN";
    public static final String RESULT_TIMEOUT = "TIMEOUT";
    public static final String RESULT_UNAVAILABLE = "UNAVAILABLE";
    public static final String RESULT_REJECTED = "REJECTED";
    public static final String RESULT_CIRCUIT_OPEN = "CIRCUIT_OPEN";

    public static final String CHANNEL_STATUS_PROCESSING = "PROCESSING";
    public static final String CHANNEL_STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String CHANNEL_STATUS_FAILED = "FAILED";
    public static final String CHANNEL_STATUS_UNKNOWN = "UNKNOWN";

    private RefundChannelOutcomes() {
    }

    public static String normalizeStatus(String status) {
        if (status == null) {
            return null;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    public static String createResult(ChannelRefund response) {
        if (response == null) {
            return RESULT_UNKNOWN;
        }
        String status = normalizeStatus(response.status());
        if (status == null) {
            return RESULT_UNKNOWN;
        }
        return switch (status) {
            case CHANNEL_STATUS_SUCCEEDED -> RESULT_SUCCESS;
            case CHANNEL_STATUS_PROCESSING -> RESULT_PROCESSING;
            case CHANNEL_STATUS_FAILED -> RESULT_FAILED;
            default -> RESULT_UNKNOWN;
        };
    }

    public static String queryResult(ChannelRefund response) {
        if (response == null) {
            return RESULT_UNKNOWN;
        }
        return createResult(response);
    }

    public static String exceptionResult(PaymentChannelException error) {
        return error == null ? RESULT_UNKNOWN : exceptionResult(error.kind());
    }

    public static String exceptionResult(PaymentChannelException.Kind kind) {
        if (kind == null) {
            return RESULT_UNKNOWN;
        }
        return switch (kind) {
            case TIMEOUT -> RESULT_TIMEOUT;
            case UNAVAILABLE -> RESULT_UNAVAILABLE;
            case CIRCUIT_OPEN -> RESULT_CIRCUIT_OPEN;
            case REJECTED -> RESULT_REJECTED;
            case UNKNOWN -> RESULT_UNKNOWN;
        };
    }

    public static long backoffMillis(int attemptNo, long baseMs, long maxMs) {
        long base = Math.max(1L, baseMs);
        long cap = Math.max(base, maxMs);
        int exponent = Math.max(0, Math.min(attemptNo - 1, 30));
        long delay = base;
        for (int index = 0; index < exponent; index++) {
            if (delay >= cap / 2) {
                delay = cap;
                break;
            }
            delay = delay * 2;
        }
        return Math.min(delay, cap);
    }

    public static String errorText(PaymentChannelException error) {
        if (error == null) {
            return "UNKNOWN";
        }
        String kind = error.kind() == null ? "UNKNOWN" : error.kind().name();
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return kind;
        }
        return truncate(kind + ": " + message, 500);
    }

    public static String failReason(ChannelRefund response, String fallback) {
        if (response != null && response.failReason() != null
                && !response.failReason().isBlank()) {
            return truncate(response.failReason().trim(), 500);
        }
        return truncate(fallback, 500);
    }

    public static String summarize(ChannelRefund response) {
        if (response == null) {
            return null;
        }
        return truncate("status=" + response.status()
                + ",channelRefundNo=" + response.channelRefundNo()
                + ",merchantRefundNo=" + response.merchantRefundNo()
                + ",amountCents=" + response.amountCents()
                + ",failReason=" + response.failReason()
                + ",completedAt=" + response.completedAt(), 1000);
    }

    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        int limit = Math.max(0, max);
        return value.length() <= limit ? value : value.substring(0, limit);
    }
}
