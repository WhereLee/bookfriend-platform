package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.payment.domain.PaymentPage;
import com.bookfriend.foundation.payment.service.PaymentService;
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
@RequestMapping("/api/payments")
public class PaymentQueryController {

    private final PaymentService payments;

    public PaymentQueryController(PaymentService payments) {
        this.payments = payments;
    }

    @GetMapping
    public PaymentPageView list(@RequestParam(defaultValue = "0") int page,
                                @RequestParam(defaultValue = "20") int size,
                                Authentication authentication) {
        return PaymentPageView.from(payments.listByUser(CurrentUser.id(authentication), page, size));
    }

    @GetMapping("/{paymentNo}")
    public PaymentController.PaymentView get(@PathVariable String paymentNo,
                                             Authentication authentication) {
        return PaymentController.PaymentView.from(
                payments.getOwned(CurrentUser.id(authentication), paymentNo));
    }

    @PostMapping("/{paymentNo}/mock-confirm")
    public PaymentController.PaymentView mockConfirm(
            @PathVariable String paymentNo,
            @RequestBody(required = false) MockConfirmRequest body,
            Authentication authentication) {
        String result = body == null ? "SUCCESS" : body.result();
        String reason = body == null ? null : body.reason();
        return PaymentController.PaymentView.from(
                payments.confirmMock(CurrentUser.id(authentication), paymentNo, result, reason));
    }

    public record MockConfirmRequest(String result, String reason) {
    }

    public record PaymentPageView(List<PaymentController.PaymentView> items, int page, int size,
                                  long total, int totalPages, boolean hasNext) {
        static PaymentPageView from(PaymentPage page) {
            return new PaymentPageView(page.items().stream()
                    .map(PaymentController.PaymentView::from).toList(), page.page(), page.size(),
                    page.total(), page.totalPages(), page.hasNext());
        }
    }
}
