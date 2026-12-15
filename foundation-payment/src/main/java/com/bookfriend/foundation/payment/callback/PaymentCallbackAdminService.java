package com.bookfriend.foundation.payment.callback;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PaymentCallbackAdminService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_REASON_LENGTH = 500;
    private static final int MAX_AUDIT_ERROR_LENGTH = 500;
    private static final Set<String> STATUSES =
            Set.of("RECEIVED", "PROCESSING", "PROCESSED", "RETRY", "DEAD");

    private final PaymentCallbackMapper callbacks;
    private final AuditService audit;
    private final JsonMapper json;
    private final Clock clock;

    public PaymentCallbackAdminService(PaymentCallbackMapper callbacks, AuditService audit,
                                       JsonMapper json, Clock clock) {
        this.callbacks = callbacks;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    public CallbackPage search(String status, String paymentNo, int page, int size) {
        int safePage = normalizePage(page);
        int safeSize = normalizeSize(size);
        String normalizedStatus = normalizeStatus(status);
        String normalizedPaymentNo = paymentNo == null || paymentNo.isBlank()
                ? null : paymentNo.trim();
        long total = callbacks.countAdmin(normalizedStatus, normalizedPaymentNo);
        List<PaymentCallbackRecord> items = callbacks.searchAdmin(normalizedStatus,
                normalizedPaymentNo, safeSize, (long) safePage * safeSize);
        return new CallbackPage(items, safePage, safeSize, total);
    }

    public PaymentCallbackRecord get(long id) {
        PaymentCallbackRecord record = callbacks.findAdminById(id);
        if (record == null) {
            throw new PaymentCallbackExceptions.CallbackNotFoundException();
        }
        return record;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentCallbackRecord replay(long id, String reason, long operatorId) {
        LocalDateTime now = LocalDateTime.now(clock);
        PaymentCallbackRecord locked = callbacks.lockById(id);
        if (locked == null) {
            throw new PaymentCallbackExceptions.CallbackNotFoundException();
        }
        if (!"DEAD".equals(locked.status())) {
            throw new PaymentCallbackExceptions.CallbackConflictException(
                    "仅 DEAD 状态的回调记录允许重放，当前状态: " + locked.status());
        }
        if (!locked.verified()) {
            throw new PaymentCallbackExceptions.CallbackConflictException("历史未验签回调记录不允许重放");
        }
        if (callbacks.replay(id, now) == 0) {
            throw new PaymentCallbackExceptions.CallbackConflictException(
                    "回调记录状态已变化，请刷新后重试");
        }
        String normalizedReason = normalizeReason(reason);
        audit.append("ADMIN", operatorId, "CALLBACK_REPLAY", "payment_callback", id,
                auditDetail(id, locked, normalizedReason));
        PaymentCallbackRecord updated = callbacks.findAdminById(id);
        if (updated == null) {
            throw new PaymentCallbackExceptions.CallbackNotFoundException();
        }
        return updated;
    }

    private String auditDetail(long id, PaymentCallbackRecord locked, String reason) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("callbackId", id);
        detail.put("paymentNo", locked.paymentNo());
        detail.put("externalTxnId", locked.externalTxnId());
        detail.put("oldStatus", "DEAD");
        detail.put("oldAttemptCount", locked.attemptCount());
        detail.put("oldLastError", truncate(locked.lastError(), MAX_AUDIT_ERROR_LENGTH));
        detail.put("reason", reason);
        try {
            return json.writeValueAsString(detail);
        } catch (RuntimeException error) {
            return "{\"callbackId\":" + id + ",\"oldStatus\":\"DEAD\"}";
        }
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(normalized)) {
            throw new IllegalArgumentException("非法回调状态: " + status);
        }
        return normalized;
    }

    private static String normalizeReason(String reason) {
        if (reason == null) {
            return null;
        }
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return truncate(trimmed, MAX_REASON_LENGTH);
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private static int normalizePage(int page) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        return page;
    }

    private static int normalizeSize(int size) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        return size;
    }

    public record CallbackPage(List<PaymentCallbackRecord> items, int page, int size, long total) {

        public int totalPages() {
            return size <= 0 ? 0 : (int) ((total + size - 1) / size);
        }

        public boolean hasNext() {
            return (long) (page + 1) * size < total;
        }
    }
}
