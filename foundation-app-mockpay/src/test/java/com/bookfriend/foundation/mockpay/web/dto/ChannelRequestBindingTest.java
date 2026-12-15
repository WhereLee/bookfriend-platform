package com.bookfriend.foundation.mockpay.web.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.domain.ChannelPaymentStatus;
import com.bookfriend.foundation.mockpay.domain.ChannelRefund;
import com.bookfriend.foundation.mockpay.domain.ChannelRefundStatus;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ChannelRequestBindingTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void bindsCreatePaymentRequestFromCoreWireFormat() {
        String body = "{\"merchantPaymentNo\":\"PAY-1\",\"amountCents\":1000,"
                + "\"subject\":\"order:1\",\"expireAt\":\"2026-12-16T06:00:00.000\","
                + "\"notifyUrl\":\"http://commerce-core:8081/api/payments/mock/callback\"}";
        CreatePaymentRequest request = JSON.readValue(body, CreatePaymentRequest.class);
        assertThat(request.merchantPaymentNo()).isEqualTo("PAY-1");
        assertThat(request.amountCents()).isEqualTo(1000L);
        assertThat(request.subject()).isEqualTo("order:1");
        assertThat(request.expireAt()).isEqualTo(LocalDateTime.of(2026, 12, 16, 6, 0, 0));
        assertThat(request.notifyUrl())
                .isEqualTo("http://commerce-core:8081/api/payments/mock/callback");

        CreatePaymentRequest plain = JSON.readValue(
                body.replace("2026-12-16T06:00:00.000", "2026-12-16T06:00:00"),
                CreatePaymentRequest.class);
        assertThat(plain.expireAt()).isEqualTo(request.expireAt());
    }

    @Test
    void bindsNullableAndRequiredFieldsAsNull() {
        CreatePaymentRequest request = JSON.readValue(
                "{\"merchantPaymentNo\":\"PAY-1\",\"amountCents\":1000,"
                        + "\"expireAt\":\"2026-12-16T06:00:00\"}",
                CreatePaymentRequest.class);
        assertThat(request.subject()).isNull();
        assertThat(request.notifyUrl()).isNull();
        CreateRefundRequest refund = JSON.readValue(
                "{\"merchantRefundNo\":\"REF-1\",\"channelPaymentNo\":\"MPAY-1\","
                        + "\"amountCents\":100}",
                CreateRefundRequest.class);
        assertThat(refund.reason()).isNull();
        assertThat(refund.amountCents()).isEqualTo(100L);
    }

    @Test
    void bindsConfirmAndCompleteRequests() {
        ConfirmPaymentRequest confirm = JSON.readValue(
                "{\"result\":\"SUCCESS\",\"reason\":null}", ConfirmPaymentRequest.class);
        assertThat(confirm.result()).isEqualTo("SUCCESS");
        assertThat(confirm.reason()).isNull();
        CompleteRefundRequest complete = JSON.readValue(
                "{\"result\":\"FAILED\",\"reason\":\"渠道拒绝\"}", CompleteRefundRequest.class);
        assertThat(complete.result()).isEqualTo("FAILED");
        assertThat(complete.reason()).isEqualTo("渠道拒绝");
    }

    @Test
    void rejectsMalformedJsonAndBadLocalDateTime() {
        assertThatThrownBy(() -> JSON.readValue("{", CreatePaymentRequest.class))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> JSON.readValue(
                "{\"merchantPaymentNo\":\"PAY-1\",\"amountCents\":1000,"
                        + "\"expireAt\":\"not-a-date\"}", CreatePaymentRequest.class))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void bindsExplicitNullAndNumericValuesInControlMap() {
        Map<?, ?> map = JSON.readValue(
                "{\"callbackDelayMillis\":500,\"nextRefundOutcome\":null,"
                        + "\"deliveryEnabled\":false}",
                Map.class);
        assertThat(map.containsKey("nextRefundOutcome")).isTrue();
        assertThat(map.get("nextRefundOutcome")).isNull();
        assertThat(map.get("callbackDelayMillis")).isInstanceOf(Integer.class);
        assertThat(map.get("deliveryEnabled")).isEqualTo(Boolean.FALSE);
    }

    @Test
    void serializesPaymentViewWithContractFieldOrderAndNulls() {
        ChannelPayment payment = new ChannelPayment(1L, "MPAY-1", "PAY-1", 1000L, "order:1",
                ChannelPaymentStatus.INITIATED, "http://mock-payment:8091/mockpay/cashier/MPAY-1",
                LocalDateTime.of(2026, 12, 16, 6, 0, 0), "http://commerce-core:8081/api/payments/mock/callback",
                null, null, null, 0,
                LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000),
                LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000));
        String expected = "{\"channelPaymentNo\":\"MPAY-1\",\"merchantPaymentNo\":\"PAY-1\","
                + "\"amountCents\":1000,\"status\":\"INITIATED\","
                + "\"payUrl\":\"http://mock-payment:8091/mockpay/cashier/MPAY-1\","
                + "\"expireAt\":\"2026-12-16T06:00:00\",\"externalTxnId\":null,"
                + "\"paidAt\":null,\"failReason\":null,"
                + "\"createdAt\":\"2026-12-16T05:30:00.123\","
                + "\"updatedAt\":\"2026-12-16T05:30:00.123\"}";
        assertThat(JSON.writeValueAsString(ChannelPaymentView.from(payment))).isEqualTo(expected);
    }

    @Test
    void serializesRefundAndControlViews() {
        ChannelRefund refund = new ChannelRefund(2L, "MREF-1", "REF-1", "MPAY-1", 100L, "用户申请",
                ChannelRefundStatus.SUCCEEDED, null, null,
                LocalDateTime.of(2026, 12, 16, 5, 31, 0, 456_000_000), 1,
                LocalDateTime.of(2026, 12, 16, 5, 30, 0), LocalDateTime.of(2026, 12, 16, 5, 31, 0, 456_000_000));
        String expected = "{\"channelRefundNo\":\"MREF-1\",\"merchantRefundNo\":\"REF-1\","
                + "\"channelPaymentNo\":\"MPAY-1\",\"amountCents\":100,\"status\":\"SUCCEEDED\","
                + "\"failReason\":null,\"completedAt\":\"2026-12-16T05:31:00.456\","
                + "\"createdAt\":\"2026-12-16T05:30:00\","
                + "\"updatedAt\":\"2026-12-16T05:31:00.456\"}";
        assertThat(JSON.writeValueAsString(ChannelRefundView.from(refund))).isEqualTo(expected);

        String control = JSON.writeValueAsString(new TestControlState(500, 1, 2, false, 250,
                "FAILED", true));
        assertThat(control).isEqualTo("{\"callbackDelayMillis\":500,\"duplicateCallbacks\":1,"
                + "\"failCallbackAttempts\":2,\"autoCompleteRefunds\":false,"
                + "\"refundCompletionDelayMillis\":250,\"nextRefundOutcome\":\"FAILED\","
                + "\"deliveryEnabled\":true}");
        assertThat(JSON.writeValueAsString(new ErrorResponse("UNAUTHORIZED", "渠道签名校验失败")))
                .isEqualTo("{\"code\":\"UNAUTHORIZED\",\"message\":\"渠道签名校验失败\"}");
    }
}
