package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.payment.callback.PaymentCallbackAdminService;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/payments/callbacks")
public class AdminPaymentCallbackController {

    private static final int SIGNATURE_SUMMARY_LENGTH = 16;

    private final PaymentCallbackAdminService callbacks;

    public AdminPaymentCallbackController(PaymentCallbackAdminService callbacks) {
        this.callbacks = callbacks;
    }

    @GetMapping
    public CallbackPageView list(@RequestParam(required = false) String status,
                                 @RequestParam(required = false) String paymentNo,
                                 @RequestParam(defaultValue = "0") int page,
                                 @RequestParam(defaultValue = "20") int size) {
        return CallbackPageView.from(callbacks.search(status, paymentNo, page, size));
    }

    @GetMapping("/{id}")
    public CallbackView get(@PathVariable long id) {
        return CallbackView.from(callbacks.get(id));
    }

    @PostMapping("/{id}/replay")
    public CallbackView replay(@PathVariable long id,
                               @RequestBody(required = false) ReplayRequest body,
                               Authentication authentication) {
        String reason = body == null ? null : body.reason();
        return CallbackView.from(callbacks.replay(id, reason, CurrentUser.id(authentication)));
    }

    public record ReplayRequest(String reason) {
    }

    public record CallbackView(
            long id,
            String paymentNo,
            String externalTxnId,
            Long amountCents,
            String callbackStatus,
            String reason,
            String status,
            boolean verified,
            boolean applied,
            int attemptCount,
            LocalDateTime nextAttemptAt,
            LocalDateTime lockedUntil,
            String lastError,
            LocalDateTime receivedAt,
            LocalDateTime processedAt,
            LocalDateTime updatedAt,
            String payloadSha256,
            String signatureSummary,
            Long signatureTimestamp,
            String signatureNonce) {

        static CallbackView from(PaymentCallbackRecord record) {
            return new CallbackView(record.id(), record.paymentNo(), record.externalTxnId(),
                    record.amountCents(), record.callbackStatus(), record.reason(),
                    record.status(), record.verified(), record.applied(), record.attemptCount(),
                    record.nextAttemptAt(), record.lockedUntil(), record.lastError(),
                    record.receivedAt(), record.processedAt(), record.updatedAt(),
                    record.payloadSha256(), signatureSummary(record.signature()),
                    record.signatureTimestamp(), record.signatureNonce());
        }

        private static String signatureSummary(String signature) {
            if (signature == null || signature.isBlank()) {
                return null;
            }
            return signature.length() <= SIGNATURE_SUMMARY_LENGTH ? signature
                    : signature.substring(0, SIGNATURE_SUMMARY_LENGTH) + "...";
        }
    }

    public record CallbackPageView(List<CallbackView> items, int page, int size, long total,
                                   int totalPages, boolean hasNext) {

        static CallbackPageView from(PaymentCallbackAdminService.CallbackPage page) {
            return new CallbackPageView(page.items().stream().map(CallbackView::from).toList(),
                    page.page(), page.size(), page.total(), page.totalPages(), page.hasNext());
        }
    }
}
