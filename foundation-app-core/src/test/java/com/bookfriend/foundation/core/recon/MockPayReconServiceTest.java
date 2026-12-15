package com.bookfriend.foundation.core.recon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.payment.channel.ChannelCallbackDeliverySnapshot;
import com.bookfriend.foundation.payment.channel.ChannelPaymentSnapshot;
import com.bookfriend.foundation.payment.channel.ChannelReconPage;
import com.bookfriend.foundation.payment.channel.ChannelRefundSnapshot;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

class MockPayReconServiceTest {

    private static final LocalDateTime CUTOVER = LocalDateTime.of(2026, 12, 1, 0, 0);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 6, 30);
    private static final long CUTOVER_EPOCH = CUTOVER.toEpochSecond(ZoneOffset.UTC);

    private MockPayReconMapper mapper;
    private MockPayReconReportStore reportStore;
    private PaymentChannelClient channel;
    private SimpleMeterRegistry metrics;
    private JsonMapper json;
    private Clock clock;
    private MockPayReconciliationService service;
    private final List<MockPayReconReportRow> inserted = new ArrayList<>();
    private long nextReportId = 1;

    @BeforeEach
    void setUp() {
        mapper = mock(MockPayReconMapper.class);
        reportStore = mock(MockPayReconReportStore.class);
        channel = mock(PaymentChannelClient.class);
        metrics = new SimpleMeterRegistry();
        json = JsonMapper.builder().build();
        clock = Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        service = new MockPayReconciliationService(mapper, reportStore, channel, metrics, json,
                clock, 24, "");
        when(mapper.listPayments()).thenReturn(List.of());
        when(mapper.listRefunds()).thenReturn(List.of());
        when(mapper.listVerifiedCallbacksSince(any(LocalDateTime.class))).thenReturn(List.of());
        when(mapper.listCrossPaymentCallbacks()).thenReturn(List.of());
        when(mapper.v27InstalledEpochSeconds()).thenReturn(CUTOVER_EPOCH);
        when(channel.reconPayments(anyLong(), anyLong(), anyInt()))
                .thenReturn(new ChannelReconPage<>(List.of(), null));
        when(channel.reconRefunds(anyLong(), anyLong(), anyInt()))
                .thenReturn(new ChannelReconPage<>(List.of(), null));
        when(channel.reconCallbacks(anyLong(), anyLong(), anyInt()))
                .thenReturn(new ChannelReconPage<>(List.of(), null));
        when(reportStore.insert(any(LocalDateTime.class), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    LocalDateTime runAt = invocation.getArgument(0);
                    String scope = invocation.getArgument(1);
                    String diffJson = invocation.getArgument(2);
                    String status = invocation.getArgument(3);
                    MockPayReconReportRow row = new MockPayReconReportRow(nextReportId++, runAt,
                            scope, diffJson, status);
                    inserted.add(row);
                    return row;
                });
    }

    @Test
    void consistentChannelAndCoreReportsOkWithLegacyAndDuplicateInfo() {
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P_OK", 700, "SUCCEEDED", "T_OK", "C_OK", NOW.minusHours(1)),
                corePayment("P_LEGACY", 500, "SUCCEEDED", "T_LEG", null, CUTOVER.minusDays(1)),
                corePayment("P_INFLIGHT", 700, "INITIATED", null, null, NOW.minusMinutes(10))));
        when(mapper.listRefunds()).thenReturn(List.of(
                coreRefund("R_OK", 100, "SUCCEEDED", "CR_OK", NOW.minusMinutes(30)),
                coreRefund("R_LEGACY", 50, "FAILED", null, CUTOVER.minusDays(1)),
                coreRefund("R_INFLIGHT", 60, "UNKNOWN", null, NOW.minusMinutes(5))));
        when(mapper.listVerifiedCallbacksSince(NOW.minusHours(24))).thenReturn(List.of(
                coreCallback(1, "P_OK", "T_OK", "H_OK", "PROCESSED")));
        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(
                List.of(channelPayment(1, "C_OK", "P_OK", 700, "PAID", "T_OK")), null));
        when(channel.reconRefunds(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(
                List.of(channelRefund(1, "CR_OK", "R_OK", "C_OK", 100, "SUCCEEDED")), null));
        when(channel.reconCallbacks(anyLong(), eq(0L), eq(200))).thenReturn(new ChannelReconPage<>(
                List.of(delivery(1, "E_DUP", "P_OK", "T_OK", "H_OK", "DELIVERED"),
                        delivery(2, "E_DUP", "P_OK", "T_OK", "H_OK", "DELIVERED")), null));

        MockPayReconReport report = service.run("manual");

        assertEquals("OK", report.status());
        assertEquals("manual", report.scope());
        assertEquals(0, report.mismatchCount());
        assertEquals(16, report.checks().size());
        assertTrue(report.checks().stream().allMatch(MockPayReconCheck::ok));
        assertEquals(1, actual(report, "legacyPaymentsIgnored"));
        assertEquals(1, actual(report, "legacyRefundsIgnored"));
        assertEquals(1, actual(report, "callbackDuplicateDeliveries"));
        assertEquals("informational", check(report, "legacyPaymentsIgnored").expected());
        assertTrue(report.diffJson().contains("\"scope\":\"manual\""));
        assertTrue(report.diffJson().contains("\"cutoverSource\":\"flyway\""));
        assertTrue(report.diffJson().contains("\"cutoverAt\":\"2026-12-01T00:00\""));
        assertEquals("P_LEGACY",
                check(report, "legacyPaymentsIgnored").detail().get(0).get("paymentNo"));

        assertEquals(1, inserted.size());
        assertEquals("OK", inserted.get(0).status());
        assertEquals("manual", inserted.get(0).scope());
        verify(reportStore).insert(eq(NOW), eq("manual"), anyString(), eq("OK"));
        verify(mapper).v27InstalledEpochSeconds();
        verify(mapper).listVerifiedCallbacksSince(NOW.minusHours(24));
        verify(channel).reconPayments(0L, 0L, 200);
        verify(channel).reconRefunds(0L, 0L, 200);
        verify(channel).reconCallbacks(anyLong(), eq(0L), eq(200));

        ArgumentCaptor<Long> lookback = ArgumentCaptor.forClass(Long.class);
        verify(channel).reconCallbacks(lookback.capture(), anyLong(), anyInt());
        long expectedLookback = System.currentTimeMillis() - 24 * 3_600_000L;
        assertTrue(Math.abs(lookback.getValue() - expectedLookback) < 5_000L);

        assertEquals(1.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(0.0, metrics.get("mockpay_recon_mismatch").gauge().value());
        assertEquals(1.0, metrics.get("mockpay_recon_run_total")
                .tag("status", "OK").counter().count());
        assertNull(metrics.find("mockpay_recon_mismatch_total").counter());
    }

    @Test
    void detectsPaymentMismatches() {
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P_AMT", 700, "SUCCEEDED", "T_AMT", "C_AMT", NOW.minusHours(1)),
                corePayment("P_ST", 700, "FAILED", null, "C_ST", NOW.minusHours(1)),
                corePayment("P_TXN", 700, "SUCCEEDED", "T_TXN_X", "C_TXN", NOW.minusHours(1)),
                corePayment("P_CHMISS", 700, "SUCCEEDED", "T_CHMISS", "C_CHMISS",
                        NOW.minusHours(1)),
                corePayment("P_UNLINKED", 700, "SUCCEEDED", "T_UNL", null, NOW.minusHours(1)),
                corePayment("P_INFLIGHT", 700, "INITIATED", null, null, NOW.minusHours(1)),
                corePayment("P_LEGACY", 500, "SUCCEEDED", "T_LEG", null, CUTOVER.minusDays(1))));
        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelPayment(1, "C_AMT", "P_AMT", 699, "PAID", "T_AMT"),
                channelPayment(2, "C_ST", "P_ST", 700, "PAID", "T_ST"),
                channelPayment(3, "C_TXN", "P_TXN", 700, "PAID", "T_TXN"),
                channelPayment(4, "C_MISS", "P_MISS", 700, "PAID", "T_MISS")), null));

        MockPayReconReport report = service.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals(5, report.mismatchCount());
        assertEquals(1, actual(report, "paymentMissingCore"));
        assertEquals(1, actual(report, "paymentAmountMismatch"));
        assertEquals(2, actual(report, "paymentSuccessMismatch"));
        assertEquals(1, actual(report, "paymentSuccessTxnMismatch"));
        assertEquals(1, actual(report, "paymentUnlinkedAfterCutover"));
        assertEquals(1, actual(report, "legacyPaymentsIgnored"));
        assertEquals(0, actual(report, "refundStateMismatch"));
        assertFalse(check(report, "paymentSuccessMismatch").ok());

        Map<String, Object> missing = detail(report, "paymentMissingCore").get(0);
        assertEquals("P_MISS", missing.get("paymentNo"));
        assertEquals("C_MISS", missing.get("channelPaymentNo"));
        Map<String, Object> amount = detail(report, "paymentAmountMismatch").get(0);
        assertEquals("P_AMT", amount.get("paymentNo"));
        assertEquals(700L, amount.get("coreAmountCents"));
        assertEquals(699L, amount.get("channelAmountCents"));
        assertTrue(values(detail(report, "paymentSuccessMismatch"), "reason")
                .containsAll(List.of("CHANNEL_PAID_CORE_NOT_SUCCEEDED",
                        "CHANNEL_PAYMENT_MISSING")));
        Map<String, Object> txn = detail(report, "paymentSuccessTxnMismatch").get(0);
        assertEquals("P_TXN", txn.get("paymentNo"));
        assertEquals("T_TXN_X", txn.get("coreExternalTxnId"));
        assertEquals("T_TXN", txn.get("channelExternalTxnId"));
        assertEquals("P_UNLINKED",
                detail(report, "paymentUnlinkedAfterCutover").get(0).get("paymentNo"));

        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(5.0, metrics.get("mockpay_recon_mismatch").gauge().value());
        assertEquals(1.0, metrics.get("mockpay_recon_mismatch_total").counter().count());
        assertEquals(1.0, metrics.get("mockpay_recon_run_total")
                .tag("status", "MISMATCH").counter().count());
    }

    @Test
    void detectsRefundMismatches() {
        when(mapper.listRefunds()).thenReturn(List.of(
                coreRefund("R_AMT", 100, "SUCCEEDED", "CR_AMT", NOW.minusHours(1)),
                coreRefund("R_FAIL", 50, "FAILED", "CR_FAIL", NOW.minusHours(1)),
                coreRefund("R_PROC", 50, "PROCESSING", "CR_PROC", NOW.minusHours(1)),
                coreRefund("R_CHFAILCOREPROC", 50, "PROCESSING", "CR_CF", NOW.minusHours(1)),
                coreRefund("R_COREFAILCHPROC", 50, "FAILED", "CR_FP", NOW.minusHours(1)),
                coreRefund("R_PROC_MISS", 50, "PROCESSING", "CR_PM", NOW.minusHours(1)),
                coreRefund("R_UNK_MISS", 50, "UNKNOWN", "CR_UM", NOW.minusHours(1)),
                coreRefund("R_FAIL_MISS", 50, "FAILED", "CR_FM", NOW.minusHours(1)),
                coreRefund("R_SUCC_MISS", 50, "SUCCEEDED", "CR_SM", NOW.minusHours(1)),
                coreRefund("R_REQ", 50, "REQUESTED", null, NOW.minusHours(1)),
                coreRefund("R_UNK", 50, "UNKNOWN", null, NOW.minusHours(1)),
                coreRefund("R_REQ_CHPROC", 50, "REQUESTED", null, NOW.minusHours(1)),
                coreRefund("R_REQ_CHFAIL", 50, "REQUESTED", null, NOW.minusHours(1)),
                coreRefund("R_UNLINKED", 50, "SUCCEEDED", null, NOW.minusHours(1)),
                coreRefund("R_UNLINKED_PROC", 50, "PROCESSING", null, NOW.minusHours(1)),
                coreRefund("R_LEGACY_SUCC", 50, "SUCCEEDED", null, CUTOVER.minusDays(1)),
                coreRefund("R_LEGACY_FAIL", 50, "FAILED", null, CUTOVER.minusDays(1)),
                coreRefund("R_CH_SUCC_CORE_FAIL", 50, "FAILED", "CR_SCF", NOW.minusHours(1)),
                coreRefund("R_CORE_SUCC_CH_PROC", 50, "SUCCEEDED", "CR_CSP", NOW.minusHours(1))));
        when(channel.reconRefunds(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelRefund(1, "CR_AMT", "R_AMT", "C1", 90, "SUCCEEDED"),
                channelRefund(2, "CR_FAIL", "R_FAIL", "C1", 50, "FAILED"),
                channelRefund(3, "CR_PROC", "R_PROC", "C1", 50, "PROCESSING"),
                channelRefund(4, "CR_CF", "R_CHFAILCOREPROC", "C1", 50, "FAILED"),
                channelRefund(5, "CR_FP", "R_COREFAILCHPROC", "C1", 50, "PROCESSING"),
                channelRefund(6, "CR_REQPROC", "R_REQ_CHPROC", "C1", 50, "PROCESSING"),
                channelRefund(7, "CR_REQFAIL", "R_REQ_CHFAIL", "C1", 50, "FAILED"),
                channelRefund(8, "CR_SCF", "R_CH_SUCC_CORE_FAIL", "C1", 50, "SUCCEEDED"),
                channelRefund(9, "CR_CSP", "R_CORE_SUCC_CH_PROC", "C1", 50, "PROCESSING"),
                channelRefund(10, "CR_ORPHAN", "R_ORPHAN", "C1", 30, "SUCCEEDED")), null));

        MockPayReconReport report = service.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals(1, actual(report, "refundMissingCore"));
        assertEquals(1, actual(report, "refundAmountMismatch"));
        assertEquals(8, actual(report, "refundStateMismatch"));
        assertEquals(1, actual(report, "refundUnlinkedAfterCutover"));
        assertEquals(2, actual(report, "legacyRefundsIgnored"));
        assertEquals(0, actual(report, "paymentSuccessMismatch"));
        assertEquals(4, report.mismatchCount());

        assertEquals("R_ORPHAN", detail(report, "refundMissingCore").get(0).get("refundNo"));
        Map<String, Object> amount = detail(report, "refundAmountMismatch").get(0);
        assertEquals("R_AMT", amount.get("refundNo"));
        assertEquals(100L, amount.get("coreAmountCents"));
        assertEquals(90L, amount.get("channelAmountCents"));
        List<Object> reasons = values(detail(report, "refundStateMismatch"), "reason");
        assertTrue(reasons.containsAll(List.of(
                "CHANNEL_SUCCEEDED_CORE_NOT_SUCCEEDED",
                "CORE_SUCCEEDED_CHANNEL_NOT_SUCCEEDED",
                "CHANNEL_FAILED_CORE_STILL_ACTIVE",
                "CORE_FAILED_CHANNEL_STILL_PROCESSING",
                "CHANNEL_REFUND_MISSING")));
        assertEquals(4, reasons.stream().filter("CHANNEL_REFUND_MISSING"::equals).count());
        assertEquals("R_UNLINKED",
                detail(report, "refundUnlinkedAfterCutover").get(0).get("refundNo"));
        List<Object> stateRefundNos = values(detail(report, "refundStateMismatch"), "refundNo");
        assertFalse(stateRefundNos.contains("R_REQ"));
        assertFalse(stateRefundNos.contains("R_UNK"));
        assertFalse(stateRefundNos.contains("R_UNLINKED_PROC"));
        assertFalse(stateRefundNos.contains("R_PROC"));
        assertFalse(stateRefundNos.contains("R_FAIL"));
        assertTrue(stateRefundNos.containsAll(List.of("R_PROC_MISS", "R_UNK_MISS",
                "R_FAIL_MISS", "R_SUCC_MISS")));
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(4.0, metrics.get("mockpay_recon_mismatch").gauge().value());
    }

    @Test
    void detectsCallbackMismatchesAndAllowsDuplicateDeliveries() {
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P1", 700, "SUCCEEDED", "T1", "C1", NOW.minusHours(1)),
                corePayment("P2", 700, "SUCCEEDED", "T2", "C2", NOW.minusHours(1)),
                corePayment("P3", 700, "SUCCEEDED", "T3", "C3", NOW.minusHours(1)),
                corePayment("P4", 700, "SUCCEEDED", "T4", "C4", NOW.minusHours(1)),
                corePayment("P5", 700, "SUCCEEDED", "T5", "C5", NOW.minusHours(1)),
                corePayment("P6", 700, "SUCCEEDED", "T6", "C6", NOW.minusHours(1)),
                corePayment("P7", 700, "SUCCEEDED", "T7", "C7", NOW.minusHours(1)),
                corePayment("P8", 700, "SUCCEEDED", "T8C", "C8", NOW.minusHours(1)),
                corePayment("P11", 700, "SUCCEEDED", "T11", "C11", NOW.minusHours(1))));
        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelPayment(1, "C1", "P1", 700, "PAID", "T1"),
                channelPayment(2, "C2", "P2", 700, "PAID", "T2"),
                channelPayment(3, "C3", "P3", 700, "PAID", "T3"),
                channelPayment(4, "C4", "P4", 700, "PAID", "T4"),
                channelPayment(5, "C5", "P5", 700, "PAID", "T5"),
                channelPayment(6, "C6", "P6", 700, "PAID", "T6"),
                channelPayment(7, "C7", "P7", 700, "PAID", "T7"),
                channelPayment(8, "C8", "P8", 700, "PAID", "T8C"),
                channelPayment(9, "C11", "P11", 700, "PAID", "T11")), null));
        when(mapper.listVerifiedCallbacksSince(NOW.minusHours(24))).thenReturn(List.of(
                coreCallback(2, "P2", "T2", "H2_X", "PROCESSED"),
                coreCallback(3, "P3", "T3", "H3", "RECEIVED"),
                coreCallback(4, "P4", "T4", "H4", "DEAD"),
                coreCallback(5, "P5", "T5", "H5", "DEAD"),
                coreCallback(6, "P6", "T6", "H6", "PROCESSED"),
                coreCallback(7, "P7", "T7", "H7", "PROCESSED"),
                coreCallback(11, "P11", "T11", "H11", "PROCESSED")));
        when(mapper.listCrossPaymentCallbacks()).thenReturn(List.of(
                new MockPayReconCrossPayment("T_CORE_CROSS", "P9,P10")));
        when(channel.reconCallbacks(anyLong(), eq(0L), eq(200))).thenReturn(new ChannelReconPage<>(
                List.of(
                        delivery(1, "E1", "P1", "T1", "H1", "DELIVERED"),
                        delivery(2, "E2", "P2", "T2", "H2", "DELIVERED"),
                        delivery(3, "E3", "P3", "T3", "H3", "DELIVERED"),
                        delivery(4, "E4", "P4", "T4", "H4", "DEAD"),
                        delivery(6, "E6", "P6", "T6", "H6", "DEAD"),
                        delivery(7, "E7A", "P7", "T7", "H7", "DELIVERED"),
                        delivery(8, "E7B", "P8", "T7", "H7", "DELIVERED"),
                        delivery(9, "E9", "P11", "T11", "H11", "DELIVERED"),
                        delivery(10, "E9", "P11", "T11", "H11", "DELIVERED")), null));

        MockPayReconReport report = service.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals(3, actual(report, "callbackMissing"));
        assertEquals(1, actual(report, "callbackNotProcessed"));
        assertEquals(3, actual(report, "callbackDead"));
        assertEquals(2, actual(report, "callbackCrossPayment"));
        assertEquals(1, actual(report, "callbackDuplicateDeliveries"));
        assertEquals(4, report.mismatchCount());
        assertEquals(0, actual(report, "paymentMissingCore"));
        assertEquals(0, actual(report, "refundStateMismatch"));

        List<Map<String, Object>> missing = detail(report, "callbackMissing");
        assertEquals(2, values(missing, "reason").stream()
                .filter("CORE_CALLBACK_MISSING"::equals).count());
        assertEquals(1, values(missing, "reason").stream()
                .filter("PAYLOAD_SHA_MISMATCH"::equals).count());
        assertTrue(values(missing, "paymentNo").containsAll(List.of("P1", "P2", "P8")));
        Map<String, Object> notProcessed = detail(report, "callbackNotProcessed").get(0);
        assertEquals("P3", notProcessed.get("paymentNo"));
        assertEquals("RECEIVED", notProcessed.get("coreStatus"));

        List<Map<String, Object>> dead = detail(report, "callbackDead");
        assertEquals(3, dead.size());
        assertTrue(values(dead, "reason").containsAll(List.of("BOTH_DEAD",
                "CHANNEL_DELIVERY_DEAD", "CORE_CALLBACK_DEAD")));
        assertTrue(values(dead, "paymentNo").containsAll(List.of("P4", "P5", "P6")));

        List<Map<String, Object>> cross = detail(report, "callbackCrossPayment");
        assertEquals(2, cross.size());
        assertEquals("T7", cross.get(0).get("externalTxnId"));
        assertEquals(List.of("P7", "P8"), cross.get(0).get("channelPaymentNos"));
        assertEquals("T_CORE_CROSS", cross.get(1).get("externalTxnId"));
        @SuppressWarnings("unchecked")
        List<String> corePaymentNos = (List<String>) cross.get(1).get("corePaymentNos");
        assertEquals(Set.of("P9", "P10"), new HashSet<>(corePaymentNos));
        assertTrue(values(cross, "externalTxnId").containsAll(List.of("T7", "T_CORE_CROSS")));

        Map<String, Object> duplicate = detail(report, "callbackDuplicateDeliveries").get(0);
        assertEquals("E9", duplicate.get("eventId"));
        assertEquals(2, duplicate.get("deliveredCount"));
        assertTrue(check(report, "callbackDuplicateDeliveries").ok());
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(4.0, metrics.get("mockpay_recon_mismatch").gauge().value());
    }

    @Test
    void channelFailureWritesMismatchReportWithoutThrowing() {
        when(channel.reconPayments(anyLong(), anyLong(), anyInt()))
                .thenThrow(new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                        "支付渠道调用超时", 0));

        MockPayReconReport report = service.run(null);

        assertEquals("MISMATCH", report.status());
        assertEquals("manual", report.scope());
        assertEquals(1, report.mismatchCount());
        assertEquals(1, report.checks().size());
        MockPayReconCheck call = report.checks().get(0);
        assertEquals("channelCall", call.name());
        assertFalse(call.ok());
        assertEquals("TIMEOUT", call.actual());
        assertEquals("SUCCESS", call.expected());
        assertTrue(report.diffJson().contains("支付渠道调用超时"));
        assertEquals(1, inserted.size());
        assertEquals("MISMATCH", inserted.get(0).status());
        assertEquals("manual", inserted.get(0).scope());
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(1.0, metrics.get("mockpay_recon_mismatch").gauge().value());
        assertEquals(1.0, metrics.get("mockpay_recon_mismatch_total").counter().count());
        assertEquals(1.0, metrics.get("mockpay_recon_run_total")
                .tag("status", "MISMATCH").counter().count());
        verify(channel, never()).reconRefunds(anyLong(), anyLong(), anyInt());

        doThrow(new IllegalStateException("boom")).when(channel)
                .reconPayments(anyLong(), anyLong(), anyInt());
        MockPayReconReport unexpected = service.run("daily");
        assertEquals("MISMATCH", unexpected.status());
        assertEquals("daily", unexpected.scope());
        assertEquals("UNKNOWN", unexpected.checks().get(0).actual());
        assertTrue(unexpected.diffJson().contains("渠道对账调用异常"));
        assertEquals(2.0, metrics.get("mockpay_recon_mismatch_total").counter().count());
        assertEquals(2.0, metrics.get("mockpay_recon_run_total")
                .tag("status", "MISMATCH").counter().count());
    }

    @Test
    void rejectsUnknownScope() {
        assertThrows(IllegalArgumentException.class, () -> service.run("cron"));
        assertTrue(inserted.isEmpty());
        verify(reportStore, never()).insert(any(), anyString(), anyString(), anyString());
    }

    @Test
    void followsPaginationCursorAcrossPages() {
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P1", 700, "SUCCEEDED", "T1", "C1", NOW.minusHours(1)),
                corePayment("P2", 700, "SUCCEEDED", "T2", "C2", NOW.minusHours(1)),
                corePayment("P3", 700, "SUCCEEDED", "T3", "C3", NOW.minusHours(1))));
        when(mapper.listRefunds()).thenReturn(List.of(
                coreRefund("R1", 50, "SUCCEEDED", "CR1", NOW.minusHours(1)),
                coreRefund("R2", 50, "SUCCEEDED", "CR2", NOW.minusHours(1))));
        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelPayment(1, "C1", "P1", 700, "PAID", "T1"),
                channelPayment(2, "C2", "P2", 700, "PAID", "T2")), 2L));
        when(channel.reconPayments(0L, 2L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelPayment(3, "C3", "P3", 700, "PAID", "T3")), null));
        when(channel.reconRefunds(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelRefund(1, "CR1", "R1", "C1", 50, "SUCCEEDED")), 1L));
        when(channel.reconRefunds(0L, 1L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelRefund(2, "CR2", "R2", "C1", 50, "SUCCEEDED")), null));

        MockPayReconReport report = service.run("manual");

        assertEquals("OK", report.status());
        assertEquals(0, report.mismatchCount());
        verify(channel).reconPayments(0L, 0L, 200);
        verify(channel).reconPayments(0L, 2L, 200);
        verify(channel).reconRefunds(0L, 0L, 200);
        verify(channel).reconRefunds(0L, 1L, 200);
    }

    @Test
    void stopsPaginationWhenCursorDoesNotAdvance() {
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P1", 700, "SUCCEEDED", "T1", "C1", NOW.minusHours(1))));
        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelPayment(1, "C1", "P1", 700, "PAID", "T1")), 0L));

        MockPayReconReport report = service.run("manual");

        assertEquals("OK", report.status());
        verify(channel, times(1)).reconPayments(0L, 0L, 200);
        verify(channel, never()).reconPayments(0L, 1L, 200);
    }

    @Test
    void failsWhenPaginationExceedsMaximumPages() {
        when(channel.reconPayments(anyLong(), anyLong(), anyInt())).thenAnswer(invocation -> {
            long afterId = invocation.getArgument(1);
            long next = afterId + 1;
            return new ChannelReconPage<>(List.of(channelPayment(next, "C" + next,
                    "P" + next, 700, "PAID", "T" + next)), next);
        });

        MockPayReconReport report = service.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals(1, report.mismatchCount());
        assertEquals("channelCall", report.checks().get(0).name());
        assertEquals("UNKNOWN", report.checks().get(0).actual());
        assertTrue(report.diffJson().contains("超过最大页数"));
        verify(channel, times(1000)).reconPayments(anyLong(), anyLong(), anyInt());
    }

    @Test
    void configuredLegacyCutoffOverridesFlywayHistory() {
        SimpleMeterRegistry otherMetrics = new SimpleMeterRegistry();
        MockPayReconciliationService configured = new MockPayReconciliationService(mapper,
                reportStore, channel, otherMetrics, json, clock, 24, "2026-12-10T00:00:00");
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P_LEGACY", 700, "SUCCEEDED", "T_L", null,
                        LocalDateTime.of(2026, 12, 5, 12, 0)),
                corePayment("P_AFTER", 700, "SUCCEEDED", "T_A", null,
                        LocalDateTime.of(2026, 12, 11, 12, 0))));

        MockPayReconReport report = configured.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals(1, actual(report, "paymentUnlinkedAfterCutover"));
        assertEquals(1, actual(report, "legacyPaymentsIgnored"));
        assertTrue(report.diffJson().contains("\"cutoverSource\":\"config\""));
        assertTrue(report.diffJson().contains("\"cutoverAt\":\"2026-12-10T00:00\""));
        verify(mapper, never()).v27InstalledEpochSeconds();
    }

    @Test
    void fallsBackToEpochCutoverWhenFlywayHistoryUnavailable() {
        when(mapper.v27InstalledEpochSeconds()).thenThrow(new RuntimeException("table missing"));
        when(mapper.listPayments()).thenReturn(List.of(
                corePayment("P_OLD", 700, "SUCCEEDED", "T_OLD", null,
                        LocalDateTime.of(2026, 12, 5, 12, 0))));

        MockPayReconReport report = service.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals(1, actual(report, "paymentUnlinkedAfterCutover"));
        assertEquals(0, actual(report, "legacyPaymentsIgnored"));
        assertTrue(report.diffJson().contains("\"cutoverSource\":\"fallback\""));
    }

    @Test
    void reportQueriesParseStoredChecksAndRefreshGauges() {
        when(reportStore.latest()).thenReturn(null);
        assertNull(service.latestReport());
        assertNull(service.report(99));
        service.refreshMetricsFromLatest();
        assertEquals(-1.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(0.0, metrics.get("mockpay_recon_mismatch").gauge().value());

        MockPayReconReport okReport = service.run("manual");
        MockPayReconReportRow okRow = inserted.get(0);
        when(reportStore.latest()).thenReturn(okRow);
        when(reportStore.find(okRow.id())).thenReturn(okRow);
        when(reportStore.list(20)).thenReturn(List.of(okRow));

        MockPayReconReport latest = service.latestReport();
        assertNotNull(latest);
        assertEquals("OK", latest.status());
        assertEquals("manual", latest.scope());
        assertEquals(16, latest.checks().size());
        assertEquals(0, latest.mismatchCount());
        assertTrue(latest.checks().stream().allMatch(MockPayReconCheck::ok));
        assertEquals(okRow.diffJson(), latest.diffJson());
        MockPayReconReport found = service.report(okRow.id());
        assertNotNull(found);
        assertEquals(okReport.id(), found.id());
        assertEquals(16, found.checks().size());
        List<MockPayReconSummary> summaries = service.reports(20);
        assertEquals(1, summaries.size());
        assertEquals("OK", summaries.get(0).status());
        assertEquals(0, summaries.get(0).mismatchCount());
        assertTrue(summaries.get(0).mismatchChecks().isEmpty());

        when(channel.reconPayments(anyLong(), anyLong(), anyInt()))
                .thenThrow(new PaymentChannelException(PaymentChannelException.Kind.UNAVAILABLE,
                        "渠道不可用", 503));
        MockPayReconReport mismatch = service.run("daily");
        assertEquals("MISMATCH", mismatch.status());
        MockPayReconReportRow mismatchRow = inserted.get(1);
        when(reportStore.latest()).thenReturn(mismatchRow);
        when(reportStore.list(20)).thenReturn(List.of(mismatchRow, okRow));

        MockPayReconReport latestMismatch = service.latestReport();
        assertEquals("MISMATCH", latestMismatch.status());
        assertEquals(1, latestMismatch.mismatchCount());
        assertEquals("channelCall", latestMismatch.checks().get(0).name());
        assertFalse(latestMismatch.checks().get(0).ok());
        List<MockPayReconSummary> mixed = service.reports(20);
        assertEquals(2, mixed.size());
        assertEquals("MISMATCH", mixed.get(0).status());
        assertEquals(1, mixed.get(0).mismatchCount());
        assertEquals(List.of("channelCall"), mixed.get(0).mismatchChecks());
        assertEquals("OK", mixed.get(1).status());
        service.refreshMetricsFromLatest();
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(1.0, metrics.get("mockpay_recon_mismatch").gauge().value());

        when(reportStore.latest()).thenReturn(okRow);
        service.refreshMetricsFromLatest();
        assertEquals(1.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(0.0, metrics.get("mockpay_recon_mismatch").gauge().value());
    }

    private static MockPayReconCheck check(MockPayReconReport report, String name) {
        return report.checks().stream().filter(check -> check.name().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError("missing check " + name));
    }

    private static long actual(MockPayReconReport report, String name) {
        Object value = check(report, name).actual();
        assertTrue(value instanceof Number, "check " + name + " should have numeric actual");
        return ((Number) value).longValue();
    }

    private static List<Map<String, Object>> detail(MockPayReconReport report, String name) {
        return check(report, name).detail();
    }

    private static List<Object> values(List<Map<String, Object>> detail, String field) {
        List<Object> values = new ArrayList<>();
        for (Map<String, Object> item : detail) {
            values.add(item.get(field));
        }
        return values;
    }

    private static MockPayReconCorePayment corePayment(String paymentNo, long amountCents,
                                                       String status, String externalTxnId,
                                                       String channelPaymentNo,
                                                       LocalDateTime createdAt) {
        return new MockPayReconCorePayment(paymentNo, amountCents, status, externalTxnId,
                channelPaymentNo, null, createdAt);
    }

    private static MockPayReconCoreRefund coreRefund(String refundNo, long amountCents,
                                                     String status, String channelRefundNo,
                                                     LocalDateTime createdAt) {
        return new MockPayReconCoreRefund(refundNo, amountCents, status, channelRefundNo, null,
                createdAt);
    }

    private static MockPayReconCoreCallback coreCallback(long id, String paymentNo,
                                                         String externalTxnId, String sha,
                                                         String status) {
        return new MockPayReconCoreCallback(id, paymentNo, externalTxnId, sha, status, 1, null,
                true, NOW.minusHours(1));
    }

    private static ChannelPaymentSnapshot channelPayment(long id, String channelPaymentNo,
                                                         String merchantPaymentNo, long amountCents,
                                                         String status, String externalTxnId) {
        return new ChannelPaymentSnapshot(id, channelPaymentNo, merchantPaymentNo, amountCents,
                status, externalTxnId, null, null, NOW.minusHours(1), NOW.minusHours(1));
    }

    private static ChannelRefundSnapshot channelRefund(long id, String channelRefundNo,
                                                       String merchantRefundNo,
                                                       String channelPaymentNo, long amountCents,
                                                       String status) {
        return new ChannelRefundSnapshot(id, channelRefundNo, merchantRefundNo, channelPaymentNo,
                amountCents, status, null, null, NOW.minusHours(1), NOW.minusHours(1));
    }

    private static ChannelCallbackDeliverySnapshot delivery(long id, String eventId,
                                                            String paymentNo, String externalTxnId,
                                                            String sha, String status) {
        return new ChannelCallbackDeliverySnapshot(id, eventId, "PAYMENT_SUCCEEDED", paymentNo,
                externalTxnId, sha, status, 1, NOW.minusHours(1), NOW.minusHours(1));
    }
}
