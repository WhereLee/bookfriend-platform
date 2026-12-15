package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments/mock")
public class MockPaymentCallbackController {

    private final PaymentCallbackIntakeService intake;

    public MockPaymentCallbackController(PaymentCallbackIntakeService intake) {
        this.intake = intake;
    }

    @PostMapping("/callback")
    public ResponseEntity<CallbackResponse> callback(
            @RequestHeader(value = PaymentChannelProtocol.TS_HEADER, required = false)
            String timestamp,
            @RequestHeader(value = PaymentChannelProtocol.NONCE_HEADER, required = false)
            String nonce,
            @RequestHeader(value = PaymentChannelProtocol.SIG_HEADER, required = false)
            String signature,
            @RequestBody(required = false) byte[] body) {
        PaymentCallbackIntakeService.CallbackAcceptResponse result =
                intake.accept(timestamp, nonce, signature, body);
        return ResponseEntity.ok(new CallbackResponse(result.accepted(), result.duplicate(),
                result.status()));
    }

    public record CallbackResponse(boolean accepted, boolean duplicate, String status) {
    }
}
