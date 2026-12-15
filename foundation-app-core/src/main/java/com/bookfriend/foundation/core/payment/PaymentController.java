package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders/{orderId}")
public class PaymentController {

    private final PaymentService payments;
    private final RefundService refunds;

    public PaymentController(PaymentService payments, RefundService refunds) {
        this.payments = payments;
        this.refunds = refunds;
    }

    @PostMapping("/payments")
    public ResponseEntity<PaymentView> pay(@PathVariable long orderId,
                                           @RequestHeader("Idempotency-Key") String idempotencyKey,
                                           Authentication authentication) {
        Payment payment = payments.pay(CurrentUser.id(authentication), orderId, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(PaymentView.from(payment));
    }

    @PostMapping("/payment-intents")
    public ResponseEntity<PaymentView> createIntent(@PathVariable long orderId,
                                                    @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                    Authentication authentication) {
        Payment payment = payments.createIntent(CurrentUser.id(authentication), orderId,
                idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(PaymentView.from(payment));
    }

    @GetMapping("/payments")
    public List<PaymentView> list(@PathVariable long orderId, Authentication authentication) {
        return payments.listByOrder(CurrentUser.id(authentication), orderId).stream()
                .map(PaymentView::from).toList();
    }

    @PostMapping("/refunds")
    public ResponseEntity<RefundView> refund(@PathVariable long orderId,
                                             @Valid @RequestBody(required = false) RefundRequest body,
                                             @RequestHeader("Idempotency-Key") String idempotencyKey,
                                             Authentication authentication) {
        Refund refund = refunds.refund(CurrentUser.id(authentication), orderId,
                body == null ? null : body.amountCents(),
                body == null ? null : body.reason(), idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(RefundView.from(refund));
    }

    public record RefundRequest(@Size(max = 500) String reason, Long amountCents) {
    }

    public record PaymentView(long id, String paymentNo, long orderId, long userId,
                              long amountCents, long refundedCents, String channel, String status,
                              String externalTxnId, LocalDateTime succeededAt,
                              String failedReason, LocalDateTime createdAt,
                              String channelPaymentNo, String channelPayUrl,
                              LocalDateTime channelExpireAt, String channelStatus,
                              LocalDateTime lastChannelSyncAt) {
        static PaymentView from(Payment payment) {
            return new PaymentView(payment.id(), payment.paymentNo(), payment.orderId(),
                    payment.userId(), payment.amountCents(), payment.refundedCents(),
                    payment.channel(), payment.status().name(), payment.externalTxnId(),
                    payment.succeededAt(), payment.failedReason(), payment.createdAt(),
                    payment.channelPaymentNo(), payment.channelPayUrl(),
                    payment.channelExpireAt(), payment.channelStatus(),
                    payment.lastChannelSyncAt());
        }
    }

    public record RefundView(long id, String refundNo, long orderId, long amountCents, String status,
                             LocalDateTime succeededAt, String channelRefundNo,
                             String channelStatus, LocalDateTime channelCompletedAt,
                             String lastError, LocalDateTime nextQueryAt) {
        static RefundView from(Refund refund) {
            return new RefundView(refund.id(), refund.refundNo(), refund.orderId(),
                    refund.amountCents(), refund.status().name(), refund.succeededAt(),
                    refund.channelRefundNo(), refund.channelStatus(),
                    refund.channelCompletedAt(), refund.lastError(), refund.nextQueryAt());
        }
    }
}
