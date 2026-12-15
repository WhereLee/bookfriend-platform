package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.payment.service.PaymentService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/payments/mock")
public class MockPaymentCallbackController {

    static final String CALLBACK_TARGET = "/api/payments/mock/callback";

    private final MockPaymentCallbackVerifier verifier;
    private final PaymentService payments;
    private final JsonMapper json;

    public MockPaymentCallbackController(MockPaymentCallbackVerifier verifier,
                                         PaymentService payments, JsonMapper json) {
        this.verifier = verifier;
        this.payments = payments;
        this.json = json;
    }

    @PostMapping("/callback")
    public ResponseEntity<CallbackResponse> callback(
            @RequestHeader(value = MockPaymentCallbackVerifier.TS_HEADER, required = false)
            String timestamp,
            @RequestHeader(value = MockPaymentCallbackVerifier.NONCE_HEADER, required = false)
            String nonce,
            @RequestHeader(value = MockPaymentCallbackVerifier.SIG_HEADER, required = false)
            String signature,
            @RequestBody(required = false) byte[] body) {
        byte[] payload = body == null ? new byte[0] : body;
        verifier.verify("POST", CALLBACK_TARGET, timestamp, nonce, payload, signature);
        MockCallbackRequest request;
        try {
            request = json.readValue(payload, MockCallbackRequest.class);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("回调负载不合法");
        }
        if (request == null) {
            throw new IllegalArgumentException("回调负载不合法");
        }
        PaymentService.CallbackResult result = payments.applyCallback(
                new PaymentService.CallbackCommand(request.paymentNo(), request.externalTxnId(),
                        request.amountCents(), request.status(), request.reason()),
                sha256Hex(payload), signature);
        return ResponseEntity.ok(new CallbackResponse(result.duplicate(), result.lateRefund(),
                result.refundNo(), PaymentController.PaymentView.from(result.payment())));
    }

    private static String sha256Hex(byte[] payload) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    public record MockCallbackRequest(String paymentNo, String externalTxnId, long amountCents,
                                      String status, String reason) {
    }

    public record CallbackResponse(boolean duplicate, boolean lateRefund, String refundNo,
                                   PaymentController.PaymentView payment) {
    }
}
