package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundPage;
import com.bookfriend.foundation.payment.service.RefundService;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class RefundQueryController {

    private final RefundService refunds;

    public RefundQueryController(RefundService refunds) {
        this.refunds = refunds;
    }

    @GetMapping("/refunds")
    public List<PaymentController.RefundView> list(Authentication authentication) {
        return refunds.listByUser(CurrentUser.id(authentication)).stream()
                .map(PaymentController.RefundView::from).toList();
    }

    @GetMapping("/refunds/{refundNo}")
    public PaymentController.RefundView get(@PathVariable String refundNo,
                                            Authentication authentication) {
        return PaymentController.RefundView.from(
                refunds.getOwned(CurrentUser.id(authentication), refundNo));
    }

    @GetMapping("/admin/refunds")
    public RefundPageView adminList(@RequestParam(required = false) Long userId,
                                    @RequestParam(required = false) Long orderId,
                                    @RequestParam(required = false) Long paymentId,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(required = false) String from,
                                    @RequestParam(required = false) String to,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        RefundPage result = refunds.searchAdmin(userId, orderId, paymentId, status,
                parseTime(from), parseTime(to), page, size);
        return new RefundPageView(result.items().stream()
                .map(PaymentController.RefundView::from).toList(), result.page(), result.size(),
                result.total(), result.totalPages(), result.hasNext());
    }

    @GetMapping("/admin/refunds/{refundNo}")
    public PaymentController.RefundView adminGet(@PathVariable String refundNo) {
        return PaymentController.RefundView.from(refunds.get(refundNo));
    }

    private static LocalDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim());
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("时间格式需为 ISO-8601 本地时间");
        }
    }

    public record RefundPageView(List<PaymentController.RefundView> items, int page, int size,
                                 long total, int totalPages, boolean hasNext) {
    }
}
