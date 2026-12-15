package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.payment.service.PaymentService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/payments")
public class AdminPaymentController {

    private final PaymentService payments;

    public AdminPaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @GetMapping
    public PaymentQueryController.PaymentPageView list(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long orderId,
            @RequestParam(required = false) String paymentNo,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return PaymentQueryController.PaymentPageView.from(
                payments.searchAdmin(userId, orderId, paymentNo, status, page, size));
    }

    @GetMapping("/{paymentNo}")
    public PaymentController.PaymentView get(@PathVariable String paymentNo) {
        return PaymentController.PaymentView.from(payments.get(paymentNo));
    }

    @PostMapping("/{paymentNo}/sync")
    public PaymentController.PaymentView syncFromChannel(@PathVariable String paymentNo) {
        return PaymentController.PaymentView.from(payments.syncFromChannel(paymentNo));
    }

    @PostMapping("/channel-sync/run")
    public Map<String, Integer> runChannelSync() {
        return Map.of("processed", payments.syncChannelPayments());
    }
}
