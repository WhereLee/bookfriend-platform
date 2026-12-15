package com.bookfriend.foundation.mockpay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.CallbackEventType;
import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.domain.ChannelPaymentStatus;
import com.bookfriend.foundation.mockpay.persistence.ChannelPaymentMapper;
import com.bookfriend.foundation.mockpay.web.ChannelApiException;
import com.bookfriend.foundation.mockpay.web.dto.ConfirmPaymentRequest;
import com.bookfriend.foundation.mockpay.web.dto.CreatePaymentRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ChannelPaymentServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-16T05:30:00.123Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000);
    private static final LocalDateTime EXPIRE_AT = LocalDateTime.of(2026, 12, 16, 6, 0, 0);
    private static final String NOTIFY = "http://commerce-core:8081/api/payments/mock/callback";
    private static final String PAY_URL_BASE = "http://mock-payment:8091";

    private ChannelPaymentMapper payments;
    private CallbackEnqueuer callbacks;
    private MockPayMetrics metrics;
    private ChannelProperties properties;
    private ChannelPaymentService service;

    @BeforeEach
    void setUp() {
        payments = mock(ChannelPaymentMapper.class);
        callbacks = mock(CallbackEnqueuer.class);
        metrics = mock(MockPayMetrics.class);
        properties = new ChannelProperties();
        service = new ChannelPaymentService(payments, properties, callbacks, metrics,
                txManager(), CLOCK);
    }

    private static PlatformTransactionManager txManager() {
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return manager;
    }

    private static CreatePaymentRequest validRequest() {
        return new CreatePaymentRequest("PAY-1", 1000L, "order:1", EXPIRE_AT, NOTIFY);
    }

    private static ChannelPayment payment(String channelPaymentNo, long id,
                                          ChannelPaymentStatus status, String externalTxnId,
                                          LocalDateTime paidAt, String failReason) {
        return new ChannelPayment(id, channelPaymentNo, "PAY-1", 1000L, "order:1", status,
                PAY_URL_BASE + "/mockpay/cashier/" + channelPaymentNo, EXPIRE_AT, NOTIFY,
                externalTxnId, paidAt, failReason, 0,
                LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000), NOW);
    }

    private static void assertApiError(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ChannelApiException.class)
                .satisfies(error -> {
                    ChannelApiException api = (ChannelApiException) error;
                    assertThat(api.status()).isEqualTo(status);
                    assertThat(api.code()).isEqualTo(code);
                });
    }

    @Test
    void createRejectsInvalidRequests() {
        List<CreatePaymentRequest> invalid = List.of(
                new CreatePaymentRequest(null, 1000L, null, EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest(" ", 1000L, null, EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest("x".repeat(65), 1000L, null, EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest("PAY-1", null, null, EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest("PAY-1", 0L, null, EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest("PAY-1", -1L, null, EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest("PAY-1", 1000L, null, null, NOTIFY),
                new CreatePaymentRequest("PAY-1", 1000L, "s".repeat(257), EXPIRE_AT, NOTIFY),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT, null),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT, " "),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT, "ftp://host/cb"),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT, "http:///cb"),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT, "http://host"),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT, "http://host/cb#frag"),
                new CreatePaymentRequest("PAY-1", 1000L, null, EXPIRE_AT,
                        "http://host/" + "a".repeat(505)));
        for (CreatePaymentRequest request : invalid) {
            assertApiError(() -> service.create(request), HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED");
        }
        assertApiError(() -> service.create(null), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        verifyNoInteractions(payments, callbacks, metrics);
    }

    @Test
    void createInsertsNewPaymentWithGeneratedNumbersAndPayUrl() {
        when(payments.findByMerchantPaymentNo("PAY-1")).thenReturn(null);
        when(payments.findByChannelPaymentNo(anyString()))
                .thenAnswer(invocation -> payment(invocation.getArgument(0), 1L,
                        ChannelPaymentStatus.INITIATED, null, null, null));

        ChannelPaymentService.PaymentCreation creation = service.create(validRequest());

        assertThat(creation.created()).isTrue();
        assertThat(creation.payment().channelPaymentNo()).startsWith("MPAY-");
        assertThat(creation.payment().status()).isEqualTo(ChannelPaymentStatus.INITIATED);
        verify(payments).insert(startsWith("MPAY-"), eq("PAY-1"), eq(1000L), eq("order:1"),
                startsWith(PAY_URL_BASE + "/mockpay/cashier/MPAY-"), eq(EXPIRE_AT), eq(NOTIFY),
                eq(NOW));
        verify(metrics).payment("created");
        verifyNoInteractions(callbacks);
    }

    @Test
    void createIdempotentReplayReturnsExistingWithoutInsert() {
        ChannelPayment existing = payment("MPAY-1", 1L, ChannelPaymentStatus.INITIATED, null,
                null, null);
        when(payments.findByMerchantPaymentNo("PAY-1")).thenReturn(existing);

        ChannelPaymentService.PaymentCreation creation = service.create(validRequest());

        assertThat(creation.created()).isFalse();
        assertThat(creation.payment()).isSameAs(existing);
        verify(payments, never()).insert(anyString(), anyString(), eq(1000L), any(), anyString(),
                any(), anyString(), any());
        verify(metrics, never()).payment("created");
    }

    @Test
    void createConflictsWhenIdempotentParametersDiffer() {
        ChannelPayment amountChanged = new ChannelPayment(1L, "MPAY-1", "PAY-1", 999L, "order:1",
                ChannelPaymentStatus.INITIATED, PAY_URL_BASE + "/mockpay/cashier/MPAY-1",
                EXPIRE_AT, NOTIFY, null, null, null, 0, NOW, NOW);
        when(payments.findByMerchantPaymentNo("PAY-1")).thenReturn(amountChanged);
        assertApiError(() -> service.create(validRequest()), HttpStatus.CONFLICT,
                "IDEMPOTENCY_CONFLICT");

        ChannelPayment expireChanged = new ChannelPayment(1L, "MPAY-1", "PAY-1", 1000L, "order:1",
                ChannelPaymentStatus.INITIATED, PAY_URL_BASE + "/mockpay/cashier/MPAY-1",
                EXPIRE_AT.plusMinutes(1), NOTIFY, null, null, null, 0, NOW, NOW);
        when(payments.findByMerchantPaymentNo("PAY-1")).thenReturn(expireChanged);
        assertApiError(() -> service.create(validRequest()), HttpStatus.CONFLICT,
                "IDEMPOTENCY_CONFLICT");

        ChannelPayment notifyChanged = new ChannelPayment(1L, "MPAY-1", "PAY-1", 1000L,
                "order:1", ChannelPaymentStatus.INITIATED,
                PAY_URL_BASE + "/mockpay/cashier/MPAY-1", EXPIRE_AT,
                "http://commerce-core:8081/api/payments/mock/callback?x=1", null, null, null, 0,
                NOW, NOW);
        when(payments.findByMerchantPaymentNo("PAY-1")).thenReturn(notifyChanged);
        assertApiError(() -> service.create(validRequest()), HttpStatus.CONFLICT,
                "IDEMPOTENCY_CONFLICT");
        verifyNoInteractions(callbacks, metrics);
    }

    @Test
    void getLookupsReturnNotFoundWhenMissing() {
        assertApiError(() -> service.get("MPAY-x"), HttpStatus.NOT_FOUND, "NOT_FOUND");
        assertApiError(() -> service.getByMerchant("PAY-x"), HttpStatus.NOT_FOUND, "NOT_FOUND");
        ChannelPayment existing = payment("MPAY-1", 1L, ChannelPaymentStatus.INITIATED, null,
                null, null);
        when(payments.findByChannelPaymentNo("MPAY-1")).thenReturn(existing);
        when(payments.findByMerchantPaymentNo("PAY-1")).thenReturn(existing);
        assertThat(service.get("MPAY-1")).isSameAs(existing);
        assertThat(service.getByMerchant("PAY-1")).isSameAs(existing);
        assertThat(service.find("MPAY-missing")).isNull();
    }

    @Test
    void confirmSuccessMarksPaidAndEnqueuesCallback() {
        ChannelPayment locked = payment("MPAY-1", 1L, ChannelPaymentStatus.INITIATED, null, null,
                null);
        ChannelPayment updated = payment("MPAY-1", 1L, ChannelPaymentStatus.PAID, "MPTXN-x", NOW,
                null);
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(locked);
        when(payments.markPaid(eq(1L), anyString(), eq(NOW))).thenReturn(1);
        when(payments.findByChannelPaymentNo("MPAY-1")).thenReturn(updated);

        ChannelPaymentService.ConfirmOutcome outcome =
                service.confirm("MPAY-1", new ConfirmPaymentRequest("SUCCESS", null));

        assertThat(outcome.payment()).isSameAs(updated);
        assertThat(outcome.metricEvent()).isEqualTo("paid");
        verify(payments).markPaid(eq(1L), startsWith("MPTXN-"), eq(NOW));
        verify(callbacks).enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_SUCCEEDED, null,
                NOW);
        verify(metrics).payment("paid");
    }

    @Test
    void confirmLateSuccessFromFailedPaymentEnqueuesNewSuccessCallback() {
        ChannelPayment locked = payment("MPAY-1", 1L, ChannelPaymentStatus.FAILED, "MPFAIL-old",
                null, "余额不足");
        ChannelPayment updated = payment("MPAY-1", 1L, ChannelPaymentStatus.PAID, "MPTXN-new", NOW,
                null);
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(locked);
        when(payments.markPaid(eq(1L), anyString(), eq(NOW))).thenReturn(1);
        when(payments.findByChannelPaymentNo("MPAY-1")).thenReturn(updated);

        ChannelPaymentService.ConfirmOutcome outcome =
                service.confirm("MPAY-1", new ConfirmPaymentRequest("SUCCESS", null));

        assertThat(outcome.payment()).isSameAs(updated);
        assertThat(outcome.metricEvent()).isEqualTo("late_paid");
        verify(payments).markPaid(eq(1L), startsWith("MPTXN-"), eq(NOW));
        verify(callbacks).enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_SUCCEEDED, null,
                NOW);
        verify(metrics).payment("late_paid");
    }

    @Test
    void confirmSuccessFromExpiredPaymentIsLateSuccess() {
        ChannelPayment locked = payment("MPAY-1", 1L, ChannelPaymentStatus.EXPIRED, null, null,
                null);
        ChannelPayment updated = payment("MPAY-1", 1L, ChannelPaymentStatus.PAID, "MPTXN-new", NOW,
                null);
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(locked);
        when(payments.markPaid(eq(1L), anyString(), eq(NOW))).thenReturn(1);
        when(payments.findByChannelPaymentNo("MPAY-1")).thenReturn(updated);

        ChannelPaymentService.ConfirmOutcome outcome =
                service.confirm("MPAY-1", new ConfirmPaymentRequest("SUCCESS", null));

        assertThat(outcome.metricEvent()).isEqualTo("late_paid");
        verify(callbacks).enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_SUCCEEDED, null,
                NOW);
    }

    @Test
    void confirmFailureMarksFailedAndEnqueuesFailureCallback() {
        ChannelPayment locked = payment("MPAY-1", 1L, ChannelPaymentStatus.INITIATED, null, null,
                null);
        ChannelPayment updated = payment("MPAY-1", 1L, ChannelPaymentStatus.FAILED, "MPFAIL-x",
                null, "余额不足");
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(locked);
        when(payments.markFailed(eq(1L), startsWith("MPFAIL-"), eq("余额不足"), eq(NOW)))
                .thenReturn(1);
        when(payments.findByChannelPaymentNo("MPAY-1")).thenReturn(updated);

        ChannelPaymentService.ConfirmOutcome outcome =
                service.confirm("MPAY-1", new ConfirmPaymentRequest("FAILED", "余额不足"));

        assertThat(outcome.payment()).isSameAs(updated);
        assertThat(outcome.metricEvent()).isEqualTo("failed");
        verify(payments).markFailed(eq(1L), startsWith("MPFAIL-"), eq("余额不足"), eq(NOW));
        verify(callbacks).enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_FAILED,
                "余额不足", NOW);
        verify(metrics).payment("failed");
    }

    @Test
    void confirmFailureWithBlankReasonUsesDefaultReason() {
        ChannelPayment locked = payment("MPAY-1", 1L, ChannelPaymentStatus.INITIATED, null, null,
                null);
        ChannelPayment updated = payment("MPAY-1", 1L, ChannelPaymentStatus.FAILED, "MPFAIL-x",
                null, "PAYMENT_FAILED");
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(locked);
        when(payments.markFailed(eq(1L), startsWith("MPFAIL-"), eq("PAYMENT_FAILED"), eq(NOW)))
                .thenReturn(1);
        when(payments.findByChannelPaymentNo("MPAY-1")).thenReturn(updated);

        service.confirm("MPAY-1", new ConfirmPaymentRequest("FAILED", "   "));

        verify(payments).markFailed(eq(1L), startsWith("MPFAIL-"), eq("PAYMENT_FAILED"), eq(NOW));
        verify(callbacks).enqueuePaymentEvent(updated, CallbackEventType.PAYMENT_FAILED,
                "PAYMENT_FAILED", NOW);
    }

    @Test
    void confirmIsIdempotentForPaidSuccessAndFailedFailure() {
        ChannelPayment paid = payment("MPAY-1", 1L, ChannelPaymentStatus.PAID, "MPTXN-1", NOW,
                null);
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(paid);
        ChannelPaymentService.ConfirmOutcome paidOutcome =
                service.confirm("MPAY-1", new ConfirmPaymentRequest("SUCCESS", null));
        assertThat(paidOutcome.payment()).isSameAs(paid);
        assertThat(paidOutcome.metricEvent()).isNull();
        verify(payments, never()).markPaid(anyLong(), anyString(), any());
        verifyNoInteractions(callbacks, metrics);

        ChannelPayment failed = payment("MPAY-2", 2L, ChannelPaymentStatus.FAILED, "MPFAIL-2",
                null, "余额不足");
        when(payments.lockByChannelPaymentNo("MPAY-2")).thenReturn(failed);
        ChannelPaymentService.ConfirmOutcome failedOutcome =
                service.confirm("MPAY-2", new ConfirmPaymentRequest("FAILED", "再次失败"));
        assertThat(failedOutcome.payment()).isSameAs(failed);
        assertThat(failedOutcome.metricEvent()).isNull();
        verify(payments, never()).markFailed(anyLong(), anyString(), anyString(), any());
        verify(callbacks, never()).enqueuePaymentEvent(any(), any(), any(), any());

        ChannelPayment expired = payment("MPAY-3", 3L, ChannelPaymentStatus.EXPIRED, null, null,
                null);
        when(payments.lockByChannelPaymentNo("MPAY-3")).thenReturn(expired);
        ChannelPaymentService.ConfirmOutcome expiredOutcome =
                service.confirm("MPAY-3", new ConfirmPaymentRequest("FAILED", null));
        assertThat(expiredOutcome.payment()).isSameAs(expired);
        assertThat(expiredOutcome.metricEvent()).isNull();
    }

    @Test
    void confirmFailureOnPaidPaymentConflicts() {
        ChannelPayment paid = payment("MPAY-1", 1L, ChannelPaymentStatus.PAID, "MPTXN-1", NOW,
                null);
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(paid);
        assertApiError(() -> service.confirm("MPAY-1", new ConfirmPaymentRequest("FAILED", "x")),
                HttpStatus.CONFLICT, "STATE_CONFLICT");
        verify(payments, never()).markPaid(anyLong(), anyString(), any());
        verify(callbacks, never()).enqueuePaymentEvent(any(), any(), any(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void confirmUnknownPaymentReturnsNotFound() {
        when(payments.lockByChannelPaymentNo("MPAY-x")).thenReturn(null);
        assertApiError(() -> service.confirm("MPAY-x", new ConfirmPaymentRequest("SUCCESS", null)),
                HttpStatus.NOT_FOUND, "NOT_FOUND");
    }

    @Test
    void confirmRejectsInvalidResultBeforeTouchingDatabase() {
        assertApiError(() -> service.confirm("MPAY-1", null), HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED");
        assertApiError(() -> service.confirm("MPAY-1", new ConfirmPaymentRequest(null, null)),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertApiError(() -> service.confirm("MPAY-1", new ConfirmPaymentRequest("PAID", null)),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertApiError(() -> service.confirm("MPAY-1", new ConfirmPaymentRequest(" ", null)),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        verifyNoInteractions(payments, callbacks, metrics);
    }

    @Test
    void expireOverdueExpiresDueCandidatesAndCountsChangedRows() {
        when(payments.findExpiredCandidateIds(NOW, 100)).thenReturn(List.of(10L, 11L, 12L));
        when(payments.expireIfDue(10L, NOW)).thenReturn(1);
        when(payments.expireIfDue(11L, NOW)).thenReturn(1);
        when(payments.expireIfDue(12L, NOW)).thenReturn(0);
        assertThat(service.expireOverdue()).isEqualTo(2);
        verify(payments).findExpiredCandidateIds(NOW, 100);
        verify(payments).expireIfDue(10L, NOW);
        verify(payments).expireIfDue(11L, NOW);
        verify(payments).expireIfDue(12L, NOW);
        verify(metrics).payment("expired", 2L);
    }

    @Test
    void expireOverdueDrainsFullBatches() {
        List<Long> firstBatch = new java.util.ArrayList<>();
        for (long id = 1; id <= 100; id++) {
            firstBatch.add(id);
        }
        when(payments.findExpiredCandidateIds(NOW, 100)).thenReturn(firstBatch, List.of(200L));
        when(payments.expireIfDue(anyLong(), eq(NOW))).thenReturn(1);
        assertThat(service.expireOverdue()).isEqualTo(101);
        verify(payments, times(2)).findExpiredCandidateIds(NOW, 100);
        verify(payments, times(101)).expireIfDue(anyLong(), eq(NOW));
        verify(metrics).payment("expired", 101L);
    }

    @Test
    void expireOverdueDoesNothingWhenNoOrdersDue() {
        when(payments.findExpiredCandidateIds(NOW, 100)).thenReturn(List.of());
        assertThat(service.expireOverdue()).isZero();
        verify(payments).findExpiredCandidateIds(NOW, 100);
        verify(payments, never()).expireIfDue(anyLong(), any());
        verify(metrics, never()).payment(eq("expired"), anyLong());
    }
}
