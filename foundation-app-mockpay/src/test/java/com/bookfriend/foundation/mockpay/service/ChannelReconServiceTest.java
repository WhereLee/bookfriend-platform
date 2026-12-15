package com.bookfriend.foundation.mockpay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.mockpay.domain.ReconCallbackItem;
import com.bookfriend.foundation.mockpay.domain.ReconPage;
import com.bookfriend.foundation.mockpay.domain.ReconPaymentItem;
import com.bookfriend.foundation.mockpay.domain.ReconRefundItem;
import com.bookfriend.foundation.mockpay.persistence.CallbackDeliveryMapper;
import com.bookfriend.foundation.mockpay.persistence.ChannelPaymentMapper;
import com.bookfriend.foundation.mockpay.persistence.ChannelRefundMapper;
import com.bookfriend.foundation.mockpay.web.ChannelApiException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ChannelReconServiceTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 16, 5, 30, 0);

    private ChannelPaymentMapper payments;
    private ChannelRefundMapper refunds;
    private CallbackDeliveryMapper callbacks;
    private ChannelReconService service;

    @BeforeEach
    void setUp() {
        payments = mock(ChannelPaymentMapper.class);
        refunds = mock(ChannelRefundMapper.class);
        callbacks = mock(CallbackDeliveryMapper.class);
        service = new ChannelReconService(payments, refunds, callbacks);
    }

    private static ReconPaymentItem paymentItem(long id) {
        return new ReconPaymentItem(id, "MPAY-" + id, "PAY-" + id, 1000L, "INITIATED", null,
                null, null, AT, AT);
    }

    private static ReconRefundItem refundItem(long id) {
        return new ReconRefundItem(id, "MREF-" + id, "REF-" + id, "MPAY-1", 100L, "PROCESSING",
                null, null, AT, AT);
    }

    private static ReconCallbackItem callbackItem(long id) {
        return new ReconCallbackItem(id, "MPEVT-" + id, "PAYMENT_SUCCEEDED", "PAY-" + id,
                "MPTXN-" + id, "sha", "DELIVERED", 1, AT, AT);
    }

    @Test
    void returnsNextAfterIdOnlyWhenProbeRowExists() {
        when(payments.reconPayments(isNull(), eq(0L), eq(3)))
                .thenReturn(List.of(paymentItem(1), paymentItem(2), paymentItem(3)));
        ReconPage<ReconPaymentItem> page = service.reconPayments(0L, 0L, 2);
        assertThat(page.items()).extracting(ReconPaymentItem::id).containsExactly(1L, 2L);
        assertThat(page.nextAfterId()).isEqualTo(2L);
        verify(payments).reconPayments(null, 0L, 3);
    }

    @Test
    void returnsNullNextAfterIdWhenNoMoreRows() {
        when(payments.reconPayments(isNull(), eq(0L), eq(3)))
                .thenReturn(List.of(paymentItem(1), paymentItem(2)));
        ReconPage<ReconPaymentItem> page = service.reconPayments(0L, 0L, 2);
        assertThat(page.items()).extracting(ReconPaymentItem::id).containsExactly(1L, 2L);
        assertThat(page.nextAfterId()).isNull();
    }

    @Test
    void returnsEmptyPageWhenNoRows() {
        when(payments.reconPayments(isNull(), eq(0L), eq(3))).thenReturn(List.of());
        ReconPage<ReconPaymentItem> page = service.reconPayments(0L, 0L, 2);
        assertThat(page.items()).isEmpty();
        assertThat(page.nextAfterId()).isNull();
    }

    @Test
    void convertsUpdatedAfterMillisUsingUtcWallTime() {
        long millis = 1_766_000_000_000L;
        LocalDateTime expectedFrom =
                LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
        when(payments.reconPayments(eq(expectedFrom), eq(5L), anyInt())).thenReturn(List.of());
        service.reconPayments(millis, 5L, 10);
        verify(payments).reconPayments(expectedFrom, 5L, 11);
    }

    @Test
    void clampsLimitAndDefaultsNonPositiveLimit() {
        when(payments.reconPayments(isNull(), eq(0L), anyInt())).thenReturn(List.of());
        service.reconPayments(0L, 0L, 500);
        verify(payments).reconPayments(null, 0L, 201);
        service.reconPayments(0L, 0L, 0);
        verify(payments).reconPayments(null, 0L, 101);
        service.reconPayments(0L, 0L, -5);
        verify(payments, times(2)).reconPayments(null, 0L, 101);
    }

    @Test
    void rejectsNegativeCursors() {
        assertThatThrownBy(() -> service.reconPayments(-1L, 0L, 10))
                .isInstanceOf(ChannelApiException.class)
                .satisfies(error -> {
                    ChannelApiException api = (ChannelApiException) error;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("BAD_REQUEST");
                });
        assertThatThrownBy(() -> service.reconPayments(0L, -1L, 10))
                .isInstanceOf(ChannelApiException.class);
        assertThatThrownBy(() -> service.reconRefunds(0L, -2L, 10))
                .isInstanceOf(ChannelApiException.class);
        assertThatThrownBy(() -> service.reconCallbacks(-3L, 0L, 10))
                .isInstanceOf(ChannelApiException.class);
        verifyNoInteractions(payments, refunds, callbacks);
    }

    @Test
    void refundsAndCallbacksUseSamePagingSemantics() {
        when(refunds.reconRefunds(isNull(), eq(10L), eq(3)))
                .thenReturn(List.of(refundItem(11), refundItem(12), refundItem(13)));
        ReconPage<ReconRefundItem> refundPage = service.reconRefunds(0L, 10L, 2);
        assertThat(refundPage.items()).extracting(ReconRefundItem::id).containsExactly(11L, 12L);
        assertThat(refundPage.nextAfterId()).isEqualTo(12L);

        when(callbacks.reconCallbacks(isNull(), eq(0L), eq(3)))
                .thenReturn(List.of(callbackItem(21), callbackItem(22), callbackItem(23)));
        ReconPage<ReconCallbackItem> callbackPage = service.reconCallbacks(0L, 0L, 2);
        assertThat(callbackPage.items()).extracting(ReconCallbackItem::id)
                .containsExactly(21L, 22L);
        assertThat(callbackPage.nextAfterId()).isEqualTo(22L);
    }

    @Test
    void callbackLookbackPassesFromToCreatedAtQuery() {
        long millis = 1_766_000_000_000L;
        LocalDateTime expectedFrom =
                LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
        when(callbacks.reconCallbacks(eq(expectedFrom), eq(0L), eq(101))).thenReturn(List.of());
        service.reconCallbacks(millis, 0L, 100);
        verify(callbacks).reconCallbacks(expectedFrom, 0L, 101);
    }

    @Test
    void fullPageWithProbeRowReportsNextAfterId() {
        when(payments.reconPayments(any(), anyLong(), anyInt()))
                .thenReturn(List.of(paymentItem(1), paymentItem(2)));
        ReconPage<ReconPaymentItem> page = service.reconPayments(0L, 0L, 1);
        assertThat(page.items()).extracting(ReconPaymentItem::id).containsExactly(1L);
        assertThat(page.nextAfterId()).isEqualTo(1L);
    }
}
