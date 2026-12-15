package com.bookfriend.foundation.core.payment;

import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.core.web.ApiExceptionHandler;
import com.bookfriend.foundation.payment.callback.PaymentCallbackExceptions;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PaymentCallbackControllerTest {

    private static final String TIMESTAMP = "1767225600";
    private static final String NONCE = "nonce-0123456789abcdef";
    private static final String SIGNATURE = "signature-value";
    private static final byte[] BODY = "{\"paymentNo\":\"PAY-1\"}".getBytes(StandardCharsets.UTF_8);

    private PaymentCallbackIntakeService intake;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        intake = mock(PaymentCallbackIntakeService.class);
        mvc = MockMvcBuilders.standaloneSetup(new MockPaymentCallbackController(intake))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void returnsAcceptedResponseFromIntake() throws Exception {
        when(intake.accept(TIMESTAMP, NONCE, SIGNATURE, BODY)).thenReturn(
                new PaymentCallbackIntakeService.CallbackAcceptResponse(true, false, "RECEIVED",
                        5L));

        mvc.perform(post("/api/payments/mock/callback")
                        .header("X-Payment-Timestamp", TIMESTAMP)
                        .header("X-Payment-Nonce", NONCE)
                        .header("X-Payment-Signature", SIGNATURE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.status").value("RECEIVED"))
                .andExpect(jsonPath("$.callbackId").doesNotExist());

        verify(intake).accept(eq(TIMESTAMP), eq(NONCE), eq(SIGNATURE), aryEq(BODY));
    }

    @Test
    void returnsDuplicateStatusForReplay() throws Exception {
        when(intake.accept(any(), any(), any(), any(byte[].class))).thenReturn(
                new PaymentCallbackIntakeService.CallbackAcceptResponse(true, true, "PROCESSED",
                        8L));

        mvc.perform(post("/api/payments/mock/callback")
                        .header("X-Payment-Timestamp", TIMESTAMP)
                        .header("X-Payment-Nonce", NONCE)
                        .header("X-Payment-Signature", SIGNATURE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.status").value("PROCESSED"));
    }

    @Test
    void mapsInvalidSignatureToUnauthorized() throws Exception {
        when(intake.accept(any(), any(), any(), any(byte[].class)))
                .thenThrow(new PaymentExceptions.InvalidCallbackSignatureException("回调签名校验失败"));

        mvc.perform(post("/api/payments/mock/callback")
                        .header("X-Payment-Timestamp", TIMESTAMP)
                        .header("X-Payment-Nonce", NONCE)
                        .header("X-Payment-Signature", "bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void passesMissingHeadersAsNullToIntake() throws Exception {
        when(intake.accept(isNull(), isNull(), isNull(), any(byte[].class)))
                .thenThrow(new PaymentExceptions.InvalidCallbackSignatureException("回调签名头缺失"));

        mvc.perform(post("/api/payments/mock/callback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void mapsInvalidPayloadToBadRequest() throws Exception {
        when(intake.accept(any(), any(), any(), any(byte[].class)))
                .thenThrow(new IllegalArgumentException("回调负载不合法"));

        mvc.perform(post("/api/payments/mock/callback")
                        .header("X-Payment-Timestamp", TIMESTAMP)
                        .header("X-Payment-Nonce", NONCE)
                        .header("X-Payment-Signature", SIGNATURE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void mapsConflictToStateConflict() throws Exception {
        when(intake.accept(any(), any(), any(), any(byte[].class)))
                .thenThrow(new PaymentCallbackExceptions.CallbackConflictException(
                        "同一回调键的负载摘要不一致"));

        mvc.perform(post("/api/payments/mock/callback")
                        .header("X-Payment-Timestamp", TIMESTAMP)
                        .header("X-Payment-Nonce", NONCE)
                        .header("X-Payment-Signature", SIGNATURE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
    }

    @Test
    void mapsStorageUnavailableToServiceUnavailable() throws Exception {
        when(intake.accept(any(), any(), any(), any(byte[].class)))
                .thenThrow(new PaymentCallbackExceptions.CallbackStorageUnavailableException(
                        "回调 nonce 存储暂不可用"));

        mvc.perform(post("/api/payments/mock/callback")
                        .header("X-Payment-Timestamp", TIMESTAMP)
                        .header("X-Payment-Nonce", NONCE)
                        .header("X-Payment-Signature", SIGNATURE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("UNAVAILABLE"));
    }
}
