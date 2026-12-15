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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.domain.ChannelPaymentStatus;
import com.bookfriend.foundation.mockpay.domain.ChannelRefund;
import com.bookfriend.foundation.mockpay.domain.ChannelRefundStatus;
import com.bookfriend.foundation.mockpay.domain.RefundResult;
import com.bookfriend.foundation.mockpay.persistence.ChannelPaymentMapper;
import com.bookfriend.foundation.mockpay.persistence.ChannelRefundMapper;
import com.bookfriend.foundation.mockpay.web.ChannelApiException;
import com.bookfriend.foundation.mockpay.web.dto.CompleteRefundRequest;
import com.bookfriend.foundation.mockpay.web.dto.CreateRefundRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ChannelRefundServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-16T05:30:00.123Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000);
    private static final LocalDateTime AUTO_AT = NOW.plusSeconds(1);

    private ChannelRefundMapper refunds;
    private ChannelPaymentMapper payments;
    private ChannelProperties properties;
    private MockPayTestControl testControl;
    private MockPayMetrics metrics;
    private ChannelRefundService service;

    @BeforeEach
    void setUp() {
        refunds = mock(ChannelRefundMapper.class);
        payments = mock(ChannelPaymentMapper.class);
        properties = new ChannelProperties();
        testControl = new MockPayTestControl(properties);
        metrics = mock(MockPayMetrics.class);
        service = new ChannelRefundService(refunds, payments, properties, testControl, metrics,
                txManager(), CLOCK);
    }

    private static PlatformTransactionManager txManager() {
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return manager;
    }

    private static ChannelPayment payment(ChannelPaymentStatus status, long amountCents) {
        return new ChannelPayment(1L, "MPAY-1", "PAY-1", amountCents, "order:1", status,
                "http://mock-payment:8091/mockpay/cashier/MPAY-1",
                LocalDateTime.of(2026, 12, 16, 6, 0, 0),
                "http://commerce-core:8081/api/payments/mock/callback", null, null, null, 0,
                NOW, NOW);
    }

    private static ChannelRefund refund(String channelRefundNo, String merchantRefundNo,
                                        long amountCents, String reason, ChannelRefundStatus status,
                                        LocalDateTime autoCompleteAt, LocalDateTime completedAt,
                                        String failReason) {
        return new ChannelRefund(1L, channelRefundNo, merchantRefundNo, "MPAY-1", amountCents,
                reason, status, failReason, autoCompleteAt, completedAt, 0, NOW,
                completedAt == null ? NOW : completedAt);
    }

    private static ChannelRefund pendingRefund(long amountCents, String reason) {
        return refund("MREF-pending", "REF-existing", amountCents, reason,
                ChannelRefundStatus.PROCESSING, null, null, null);
    }

    private static CreateRefundRequest validRequest() {
        return new CreateRefundRequest("REF-1", "MPAY-1", 300L, "用户申请");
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
        List<CreateRefundRequest> invalid = List.of(
                new CreateRefundRequest(null, "MPAY-1", 100L, null),
                new CreateRefundRequest(" ", "MPAY-1", 100L, null),
                new CreateRefundRequest("x".repeat(65), "MPAY-1", 100L, null),
                new CreateRefundRequest("REF-1", null, 100L, null),
                new CreateRefundRequest("REF-1", " ", 100L, null),
                new CreateRefundRequest("REF-1", "y".repeat(65), 100L, null),
                new CreateRefundRequest("REF-1", "MPAY-1", null, null),
                new CreateRefundRequest("REF-1", "MPAY-1", 0L, null),
                new CreateRefundRequest("REF-1", "MPAY-1", -5L, null));
        for (CreateRefundRequest request : invalid) {
            assertApiError(() -> service.create(request), HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED");
        }
        assertApiError(() -> service.create(null), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        verifyNoInteractions(refunds, payments, metrics);
    }

    @Test
    void createRejectsUnknownPayment() {
        when(payments.lockByChannelPaymentNo("MPAY-1")).thenReturn(null);
        assertApiError(() -> service.create(validRequest()), HttpStatus.NOT_FOUND, "NOT_FOUND");
        verify(refunds, never()).insert(anyString(), anyString(), anyString(), anyLong(),
                any(), any(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void createRejectsPaymentThatIsNotPaid() {
        when(payments.lockByChannelPaymentNo("MPAY-1"))
                .thenReturn(payment(ChannelPaymentStatus.INITIATED, 1000L));
        assertApiError(() -> service.create(validRequest()), HttpStatus.CONFLICT,
                "STATE_CONFLICT");
        when(payments.lockByChannelPaymentNo("MPAY-1"))
                .thenReturn(payment(ChannelPaymentStatus.EXPIRED, 1000L));
        assertApiError(() -> service.create(validRequest()), HttpStatus.CONFLICT,
                "STATE_CONFLICT");
        verify(refunds, never()).insert(anyString(), anyString(), anyString(), anyLong(),
                any(), any(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void createRejectsRefundExceedingRemainingAmount() {
        when(payments.lockByChannelPaymentNo("MPAY-1"))
                .thenReturn(payment(ChannelPaymentStatus.PAID, 1000L));
        when(refunds.lockByPayment("MPAY-1")).thenReturn(List.of(
                refund("MREF-1", "REF-old-1", 600L, null, ChannelRefundStatus.SUCCEEDED, null, NOW, null),
                refund("MREF-2", "REF-old-2", 400L, null, ChannelRefundStatus.FAILED, null, NOW, "x"),
                refund("MREF-3", "REF-old-3", 200L, null, ChannelRefundStatus.PROCESSING, null, null, null)));
        assertApiError(() -> service.create(validRequest()), HttpStatus.CONFLICT,
                "STATE_CONFLICT");
        verify(refunds, never()).insert(anyString(), anyString(), anyString(), anyLong(),
                any(), any(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void createAllowsExactRemainingAmountAndExcludesFailedRefunds() {
        when(payments.lockByChannelPaymentNo("MPAY-1"))
                .thenReturn(payment(ChannelPaymentStatus.PAID, 1000L));
        when(refunds.lockByPayment("MPAY-1")).thenReturn(List.of(
                refund("MREF-1", "REF-old-1", 600L, null, ChannelRefundStatus.SUCCEEDED, null, NOW, null),
                refund("MREF-2", "REF-old-2", 900L, null, ChannelRefundStatus.FAILED, null, NOW, "x"),
                refund("MREF-3", "REF-old-3", 100L, null, ChannelRefundStatus.PROCESSING, null, null, null)));
        when(refunds.findByChannelRefundNo(anyString()))
                .thenAnswer(invocation -> refund(invocation.getArgument(0), "REF-1", 300L,
                        "用户申请", ChannelRefundStatus.PROCESSING, AUTO_AT, null, null));

        ChannelRefundService.RefundCreation creation = service.create(validRequest());

        assertThat(creation.created()).isTrue();
        assertThat(creation.refund().channelRefundNo()).startsWith("MREF-");
        verify(refunds).insert(startsWith("MREF-"), eq("REF-1"), eq("MPAY-1"), eq(300L),
                eq("用户申请"), eq(AUTO_AT), eq(NOW));
        verify(metrics).refund("created");
    }

    @Test
    void createIdempotentReplayReturnsExistingAndConflictsOnChangedParameters() {
        ChannelRefund existing = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.PROCESSING, AUTO_AT, null, null);
        when(refunds.findByMerchantRefundNo("REF-1")).thenReturn(existing);

        ChannelRefundService.RefundCreation replay = service.create(validRequest());
        assertThat(replay.created()).isFalse();
        assertThat(replay.refund()).isSameAs(existing);
        verify(refunds, never()).insert(anyString(), anyString(), anyString(), anyLong(),
                any(), any(), any());
        verifyNoInteractions(payments, metrics);

        assertApiError(() -> service.create(new CreateRefundRequest("REF-1", "MPAY-1", 301L,
                        "用户申请")), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertApiError(() -> service.create(new CreateRefundRequest("REF-1", "MPAY-1", 300L,
                        "其他原因")), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertApiError(() -> service.create(new CreateRefundRequest("REF-1", "MPAY-2", 300L,
                        "用户申请")), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        verify(refunds, never()).insert(anyString(), anyString(), anyString(), anyLong(),
                any(), any(), any());
    }

    @Test
    void autoCompleteConsumesNextOutcomeAndBindsFailedToNewRefund() {
        testControl.setNextRefundOutcome(RefundResult.FAILED);
        testControl.setRefundCompletionDelayMillis(200);
        when(payments.lockByChannelPaymentNo("MPAY-1"))
                .thenReturn(payment(ChannelPaymentStatus.PAID, 1000L));
        when(refunds.lockByPayment("MPAY-1")).thenReturn(List.of());
        when(refunds.findByChannelRefundNo(anyString()))
                .thenAnswer(invocation -> refund(invocation.getArgument(0), "REF-1", 300L,
                        "用户申请", ChannelRefundStatus.PROCESSING, NOW.plusNanos(200_000_000L),
                        null, null));

        service.create(validRequest());

        ArgumentCaptor<String> channelRefundNo = ArgumentCaptor.forClass(String.class);
        verify(refunds).insert(channelRefundNo.capture(), eq("REF-1"), eq("MPAY-1"), eq(300L),
                eq("用户申请"), eq(NOW.plusNanos(200_000_000L)), eq(NOW));
        assertThat(testControl.nextRefundOutcome()).isNull();
        assertThat(testControl.takeBoundRefundOutcome(channelRefundNo.getValue()))
                .isEqualTo(RefundResult.FAILED);
    }

    @Test
    void autoCompleteDisabledLeavesNextOutcomeUnconsumed() {
        testControl.setNextRefundOutcome(RefundResult.FAILED);
        testControl.setAutoCompleteRefunds(false);
        when(payments.lockByChannelPaymentNo("MPAY-1"))
                .thenReturn(payment(ChannelPaymentStatus.PAID, 1000L));
        when(refunds.lockByPayment("MPAY-1")).thenReturn(List.of());
        when(refunds.findByChannelRefundNo(anyString()))
                .thenAnswer(invocation -> refund(invocation.getArgument(0), "REF-1", 300L,
                        "用户申请", ChannelRefundStatus.PROCESSING, null, null, null));

        service.create(validRequest());

        ArgumentCaptor<String> channelRefundNo = ArgumentCaptor.forClass(String.class);
        verify(refunds).insert(channelRefundNo.capture(), eq("REF-1"), eq("MPAY-1"), eq(300L),
                eq("用户申请"), isNull(), eq(NOW));
        assertThat(testControl.nextRefundOutcome()).isEqualTo(RefundResult.FAILED);
        assertThat(testControl.takeBoundRefundOutcome(channelRefundNo.getValue())).isNull();
    }

    @Test
    void completeSucceededMarksTerminalAndCountsMetric() {
        ChannelRefund locked = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.PROCESSING, AUTO_AT, null, null);
        ChannelRefund updated = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.SUCCEEDED, null, NOW, null);
        when(refunds.lockByChannelRefundNo("MREF-1")).thenReturn(locked);
        when(refunds.markTerminal(1L, "SUCCEEDED", null, NOW)).thenReturn(1);
        when(refunds.findByChannelRefundNo("MREF-1")).thenReturn(updated);

        ChannelRefund result = service.complete("MREF-1",
                new CompleteRefundRequest("SUCCEEDED", null));

        assertThat(result).isSameAs(updated);
        verify(refunds).markTerminal(1L, "SUCCEEDED", null, NOW);
        verify(metrics).refund("succeeded");
    }

    @Test
    void completeFailedUsesReasonOrDefault() {
        ChannelRefund locked = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.PROCESSING, null, null, null);
        ChannelRefund updated = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.FAILED, null, NOW, "渠道拒绝");
        when(refunds.lockByChannelRefundNo("MREF-1")).thenReturn(locked);
        when(refunds.markTerminal(1L, "FAILED", "渠道拒绝", NOW)).thenReturn(1);
        when(refunds.markTerminal(1L, "FAILED", "REFUND_FAILED", NOW)).thenReturn(1);
        when(refunds.findByChannelRefundNo("MREF-1")).thenReturn(updated);

        service.complete("MREF-1", new CompleteRefundRequest("FAILED", "渠道拒绝"));
        service.complete("MREF-1", new CompleteRefundRequest("FAILED", "  "));

        verify(refunds).markTerminal(1L, "FAILED", "渠道拒绝", NOW);
        verify(refunds).markTerminal(1L, "FAILED", "REFUND_FAILED", NOW);
        verify(metrics, org.mockito.Mockito.times(2)).refund("failed");
    }

    @Test
    void completeIsIdempotentAndConflictsOnDifferentTerminalResult() {
        ChannelRefund succeeded = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.SUCCEEDED, null, NOW, null);
        when(refunds.lockByChannelRefundNo("MREF-1")).thenReturn(succeeded);
        ChannelRefund same = service.complete("MREF-1",
                new CompleteRefundRequest("SUCCEEDED", null));
        assertThat(same).isSameAs(succeeded);
        assertApiError(() -> service.complete("MREF-1",
                new CompleteRefundRequest("FAILED", "x")), HttpStatus.CONFLICT, "STATE_CONFLICT");
        verify(refunds, never()).markTerminal(anyLong(), anyString(), any(), any());
        verifyNoInteractions(metrics);

        ChannelRefund failed = refund("MREF-2", "REF-2", 300L, "用户申请",
                ChannelRefundStatus.FAILED, null, NOW, "x");
        when(refunds.lockByChannelRefundNo("MREF-2")).thenReturn(failed);
        ChannelRefund sameFailed = service.complete("MREF-2",
                new CompleteRefundRequest("FAILED", "other"));
        assertThat(sameFailed).isSameAs(failed);
        assertApiError(() -> service.complete("MREF-2",
                new CompleteRefundRequest("SUCCEEDED", null)), HttpStatus.CONFLICT,
                "STATE_CONFLICT");
        verify(refunds, never()).markTerminal(anyLong(), anyString(), any(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void completeUnknownPaymentAndInvalidResult() {
        when(refunds.lockByChannelRefundNo("MREF-x")).thenReturn(null);
        assertApiError(() -> service.complete("MREF-x",
                new CompleteRefundRequest("SUCCEEDED", null)), HttpStatus.NOT_FOUND, "NOT_FOUND");
        assertApiError(() -> service.complete("MREF-1", null), HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED");
        assertApiError(() -> service.complete("MREF-1",
                new CompleteRefundRequest("SUCCESS", null)), HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED");
        assertApiError(() -> service.complete("MREF-1",
                new CompleteRefundRequest(" ", null)), HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED");
    }

    @Test
    void completeDueAutoUsesBoundFailedOutcomeThenDefaultsToSucceeded() {
        ChannelRefund dueFailed = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.PROCESSING, NOW.minusSeconds(1), null, null);
        ChannelRefund failed = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.FAILED, null, NOW, "REFUND_FAILED");
        testControl.bindRefundOutcome("MREF-1", RefundResult.FAILED);
        when(refunds.findDueAuto(NOW, 100)).thenReturn(List.of(dueFailed));
        when(refunds.lockByChannelRefundNo("MREF-1")).thenReturn(dueFailed);
        when(refunds.markTerminal(1L, "FAILED", "REFUND_FAILED", NOW)).thenReturn(1);
        when(refunds.findByChannelRefundNo("MREF-1")).thenReturn(failed);
        assertThat(service.completeDueAuto()).isEqualTo(1);
        verify(refunds).markTerminal(1L, "FAILED", "REFUND_FAILED", NOW);
        verify(metrics).refund("failed");
        assertThat(testControl.takeBoundRefundOutcome("MREF-1")).isNull();

        ChannelRefund dueOk = refund("MREF-2", "REF-2", 200L, "用户申请",
                ChannelRefundStatus.PROCESSING, NOW.minusSeconds(1), null, null);
        ChannelRefund succeeded = refund("MREF-2", "REF-2", 200L, "用户申请",
                ChannelRefundStatus.SUCCEEDED, null, NOW, null);
        when(refunds.findDueAuto(NOW, 100)).thenReturn(List.of(dueOk));
        when(refunds.lockByChannelRefundNo("MREF-2")).thenReturn(dueOk);
        when(refunds.markTerminal(1L, "SUCCEEDED", null, NOW)).thenReturn(1);
        when(refunds.findByChannelRefundNo("MREF-2")).thenReturn(succeeded);
        assertThat(service.completeDueAuto()).isEqualTo(1);
        verify(metrics).refund("succeeded");
    }

    @Test
    void completeDueAutoSkipsRefundNotYetDueOrAlreadyTerminal() {
        ChannelRefund notDue = refund("MREF-1", "REF-1", 300L, "用户申请",
                ChannelRefundStatus.PROCESSING, NOW.plusSeconds(5), null, null);
        when(refunds.findDueAuto(NOW, 100)).thenReturn(List.of(notDue));
        when(refunds.lockByChannelRefundNo("MREF-1")).thenReturn(notDue);
        assertThat(service.completeDueAuto()).isZero();

        ChannelRefund terminal = refund("MREF-2", "REF-2", 300L, "用户申请",
                ChannelRefundStatus.SUCCEEDED, NOW.minusSeconds(1), NOW, null);
        when(refunds.findDueAuto(NOW, 100)).thenReturn(List.of(terminal));
        when(refunds.lockByChannelRefundNo("MREF-2")).thenReturn(terminal);
        assertThat(service.completeDueAuto()).isZero();

        verify(refunds, never()).markTerminal(anyLong(), anyString(), any(), any());
        verifyNoInteractions(metrics);
    }

    @Test
    void getLookupsReturnNotFoundWhenMissing() {
        assertApiError(() -> service.get("MREF-x"), HttpStatus.NOT_FOUND, "NOT_FOUND");
        assertApiError(() -> service.getByMerchant("REF-x"), HttpStatus.NOT_FOUND, "NOT_FOUND");
        ChannelRefund existing = pendingRefund(100L, "用户申请");
        when(refunds.findByChannelRefundNo("MREF-pending")).thenReturn(existing);
        when(refunds.findByMerchantRefundNo("REF-existing")).thenReturn(existing);
        assertThat(service.get("MREF-pending")).isSameAs(existing);
        assertThat(service.getByMerchant("REF-existing")).isSameAs(existing);
    }
}
