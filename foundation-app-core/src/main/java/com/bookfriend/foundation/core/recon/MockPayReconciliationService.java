package com.bookfriend.foundation.core.recon;

import com.bookfriend.foundation.payment.channel.ChannelCallbackDeliverySnapshot;
import com.bookfriend.foundation.payment.channel.ChannelPaymentSnapshot;
import com.bookfriend.foundation.payment.channel.ChannelReconPage;
import com.bookfriend.foundation.payment.channel.ChannelRefundSnapshot;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class MockPayReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(MockPayReconciliationService.class);
    private static final int PAGE_SIZE = 200;
    private static final int MAX_PAGES = 1000;
    private static final int LEGACY_DETAIL_LIMIT = 20;
    private static final int DUPLICATE_DETAIL_LIMIT = 50;
    private static final String SCOPE_DAILY = "daily";
    private static final String SCOPE_MANUAL = "manual";
    private static final String STATUS_OK = "OK";
    private static final String STATUS_MISMATCH = "MISMATCH";
    private static final String INFORMATIONAL = "informational";
    private static final LocalDateTime FALLBACK_CUTOVER = LocalDateTime.of(1970, 1, 1, 0, 0);

    private final MockPayReconMapper mapper;
    private final MockPayReconReportStore reportStore;
    private final PaymentChannelClient channel;
    private final JsonMapper json;
    private final Clock clock;
    private final int lookbackHours;
    private final String configuredLegacyCutoff;
    private final MeterRegistry metrics;
    private final AtomicLong mismatchGauge = new AtomicLong();
    private final AtomicLong okGauge = new AtomicLong(-1L);

    public MockPayReconciliationService(
            MockPayReconMapper mapper,
            MockPayReconReportStore reportStore,
            PaymentChannelClient channel,
            MeterRegistry metrics,
            JsonMapper json,
            Clock clock,
            @Value("${bookfriend.mockpay-recon.lookback-hours:24}") int lookbackHours,
            @Value("${bookfriend.mockpay-recon.legacy-cutoff:}") String legacyCutoff) {
        this.mapper = mapper;
        this.reportStore = reportStore;
        this.channel = channel;
        this.metrics = metrics;
        this.json = json;
        this.clock = clock;
        this.lookbackHours = Math.max(0, lookbackHours);
        this.configuredLegacyCutoff = legacyCutoff == null ? "" : legacyCutoff.trim();
        Gauge.builder("mockpay_recon_mismatch", mismatchGauge, AtomicLong::get)
                .description("Number of mismatched checks in the latest mockpay recon run")
                .register(metrics);
        Gauge.builder("bookfriend_mockpay_recon_ok", okGauge, AtomicLong::get)
                .description("Latest mockpay recon status: 1=OK, 0=MISMATCH, -1=not run yet")
                .register(metrics);
    }

    public MockPayReconReport run(String scope) {
        String normalizedScope = normalizeScope(scope);
        LocalDateTime runAt = LocalDateTime.now(clock);
        Cutover cutover = resolveCutover();
        List<MockPayReconCheck> checks;
        try {
            ChannelData data = fetchChannelData();
            checks = reconcile(data, cutover, runAt);
        } catch (PaymentChannelException error) {
            checks = List.of(channelFailureCheck(error));
            log.error("mockpay recon channel call failed kind={} message={}", error.kind(),
                    error.getMessage());
        }
        int mismatchCount = (int) checks.stream().filter(check -> !check.ok()).count();
        boolean ok = mismatchCount == 0;
        String status = ok ? STATUS_OK : STATUS_MISMATCH;
        MockPayReconPayload payload = new MockPayReconPayload(normalizedScope, runAt.toString(),
                cutover.at().toString(), cutover.source(), checks);
        String diffJson = json.writeValueAsString(payload);
        MockPayReconReportRow row = reportStore.insert(runAt, normalizedScope, diffJson, status);
        applyMetrics(status, mismatchCount);
        metrics.counter("mockpay_recon_run_total", "status", status).increment();
        if (ok) {
            log.info("mockpay recon ok run_id={} scope={} checks={}", row.id(), normalizedScope,
                    checks.size());
        } else {
            metrics.counter("mockpay_recon_mismatch_total").increment();
            log.warn("mockpay recon mismatch run_id={} scope={} mismatch_checks={}", row.id(),
                    normalizedScope, mismatchCount);
        }
        return new MockPayReconReport(row.id(), row.runAt(), row.scope(), row.status(),
                mismatchCount, checks, row.diffJson());
    }

    public MockPayReconReport latestReport() {
        return toReport(reportStore.latest());
    }

    public MockPayReconReport report(long id) {
        return toReport(reportStore.find(id));
    }

    public List<MockPayReconSummary> reports(int limit) {
        int safeLimit = Math.min(100, Math.max(1, limit));
        List<MockPayReconSummary> summaries = new ArrayList<>();
        for (MockPayReconReportRow row : reportStore.list(safeLimit)) {
            List<MockPayReconCheck> checks = parseChecks(row.diffJson());
            List<String> mismatchChecks = new ArrayList<>();
            for (MockPayReconCheck check : checks) {
                if (!check.ok()) {
                    mismatchChecks.add(check.name());
                }
            }
            summaries.add(new MockPayReconSummary(row.id(), row.runAt(), row.scope(),
                    row.status(), mismatchCount(row.status(), mismatchChecks.size()),
                    mismatchChecks));
        }
        return summaries;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void refreshMetricsFromLatest() {
        try {
            MockPayReconReportRow latest = reportStore.latest();
            if (latest == null) {
                okGauge.set(-1L);
                mismatchGauge.set(0L);
                return;
            }
            List<MockPayReconCheck> checks = parseChecks(latest.diffJson());
            int failed = (int) checks.stream().filter(check -> !check.ok()).count();
            applyMetrics(latest.status(), mismatchCount(latest.status(), failed));
        } catch (RuntimeException error) {
            log.warn("mockpay recon metrics refresh failed error={}",
                    error.getClass().getSimpleName());
        }
    }

    private MockPayReconReport toReport(MockPayReconReportRow row) {
        if (row == null) {
            return null;
        }
        List<MockPayReconCheck> checks = parseChecks(row.diffJson());
        int failed = (int) checks.stream().filter(check -> !check.ok()).count();
        return new MockPayReconReport(row.id(), row.runAt(), row.scope(), row.status(),
                mismatchCount(row.status(), failed), checks, row.diffJson());
    }

    private List<MockPayReconCheck> parseChecks(String diffJson) {
        try {
            MockPayReconPayload payload = json.readValue(diffJson, MockPayReconPayload.class);
            if (payload == null || payload.checks() == null) {
                return List.of();
            }
            return payload.checks();
        } catch (RuntimeException error) {
            log.warn("mockpay recon report parse failed error={}",
                    error.getClass().getSimpleName());
            return List.of();
        }
    }

    private static int mismatchCount(String status, int failedChecks) {
        if (!STATUS_MISMATCH.equals(status)) {
            return 0;
        }
        return Math.max(1, failedChecks);
    }

    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return SCOPE_MANUAL;
        }
        String normalized = scope.trim();
        if (SCOPE_MANUAL.equals(normalized) || SCOPE_DAILY.equals(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException("scope 仅支持 manual 或 daily");
    }

    private void applyMetrics(String status, int mismatchCount) {
        okGauge.set(STATUS_OK.equals(status) ? 1L : 0L);
        mismatchGauge.set(STATUS_MISMATCH.equals(status) ? mismatchCount : 0L);
    }

    private Cutover resolveCutover() {
        if (!configuredLegacyCutoff.isEmpty()) {
            try {
                LocalDateTime parsed = LocalDateTime.parse(
                        configuredLegacyCutoff.replace(' ', 'T'));
                return new Cutover(parsed, "config");
            } catch (DateTimeParseException error) {
                log.warn("invalid configured legacy cutoff value={}", configuredLegacyCutoff);
            }
        }
        try {
            Long epochSeconds = mapper.v27InstalledEpochSeconds();
            if (epochSeconds != null) {
                return new Cutover(LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds),
                        ZoneOffset.UTC), "flyway");
            }
        } catch (RuntimeException error) {
            log.warn("failed to resolve V27 installed_on error={}",
                    error.getClass().getSimpleName());
        }
        return new Cutover(FALLBACK_CUTOVER, "fallback");
    }

    private ChannelData fetchChannelData() {
        List<ChannelPaymentSnapshot> payments = fetchAll("payments",
                afterId -> channel.reconPayments(0L, afterId, PAGE_SIZE));
        List<ChannelRefundSnapshot> refunds = fetchAll("refunds",
                afterId -> channel.reconRefunds(0L, afterId, PAGE_SIZE));
        long updatedAfterMillis = Math.max(0L,
                System.currentTimeMillis() - lookbackHours * 3_600_000L);
        List<ChannelCallbackDeliverySnapshot> callbacks = fetchAll("callbacks",
                afterId -> channel.reconCallbacks(updatedAfterMillis, afterId, PAGE_SIZE));
        return new ChannelData(payments, refunds, callbacks);
    }

    private <T> List<T> fetchAll(String label, LongFunction<ChannelReconPage<T>> fetcher) {
        List<T> items = new ArrayList<>();
        long afterId = 0L;
        for (int page = 0; page < MAX_PAGES; page++) {
            ChannelReconPage<T> result;
            try {
                result = fetcher.apply(afterId);
            } catch (PaymentChannelException error) {
                throw error;
            } catch (RuntimeException error) {
                throw new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                        "渠道对账调用异常: " + label + " " + error.getClass().getSimpleName(), 0,
                        error);
            }
            if (result == null) {
                throw new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                        "渠道对账响应为空: " + label, 0);
            }
            List<T> pageItems = result.items() == null ? List.of() : result.items();
            items.addAll(pageItems);
            Long next = result.nextAfterId();
            if (next == null || next <= afterId || pageItems.isEmpty()) {
                return items;
            }
            afterId = next;
        }
        throw new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                "渠道对账分页超过最大页数: " + label, 0);
    }

    private List<MockPayReconCheck> reconcile(ChannelData data, Cutover cutover,
                                              LocalDateTime runAt) {
        Map<String, MockPayReconCorePayment> corePayments = loadCorePayments();
        Map<String, MockPayReconCoreRefund> coreRefunds = loadCoreRefunds();
        List<MockPayReconCoreCallback> coreCallbacks = mapper.listVerifiedCallbacksSince(
                runAt.minusHours(lookbackHours));
        Map<String, MockPayReconCoreCallback> callbacksByKey = new HashMap<>();
        for (MockPayReconCoreCallback callback : coreCallbacks) {
            callbacksByKey.put(callbackKey(callback.paymentNo(), callback.externalTxnId()),
                    callback);
        }
        Map<String, ChannelPaymentSnapshot> channelPayments = indexChannelPayments(
                data.payments());
        Map<String, ChannelRefundSnapshot> channelRefunds = indexChannelRefunds(data.refunds());
        Findings findings = new Findings();
        reconcilePayments(corePayments, channelPayments, cutover, findings);
        reconcileRefunds(coreRefunds, channelRefunds, cutover, findings);
        reconcileCallbacks(data, corePayments, channelPayments, coreCallbacks, callbacksByKey,
                findings);
        return buildChecks(findings);
    }

    private Map<String, MockPayReconCorePayment> loadCorePayments() {
        Map<String, MockPayReconCorePayment> payments = new LinkedHashMap<>();
        for (MockPayReconCorePayment payment : mapper.listPayments()) {
            if (payment.paymentNo() != null) {
                payments.put(payment.paymentNo(), payment);
            }
        }
        return payments;
    }

    private Map<String, MockPayReconCoreRefund> loadCoreRefunds() {
        Map<String, MockPayReconCoreRefund> refunds = new LinkedHashMap<>();
        for (MockPayReconCoreRefund refund : mapper.listRefunds()) {
            if (refund.refundNo() != null) {
                refunds.put(refund.refundNo(), refund);
            }
        }
        return refunds;
    }

    private static Map<String, ChannelPaymentSnapshot> indexChannelPayments(
            List<ChannelPaymentSnapshot> payments) {
        Map<String, ChannelPaymentSnapshot> indexed = new LinkedHashMap<>();
        for (ChannelPaymentSnapshot payment : payments) {
            if (payment.merchantPaymentNo() != null) {
                indexed.put(payment.merchantPaymentNo(), payment);
            }
        }
        return indexed;
    }

    private static Map<String, ChannelRefundSnapshot> indexChannelRefunds(
            List<ChannelRefundSnapshot> refunds) {
        Map<String, ChannelRefundSnapshot> indexed = new LinkedHashMap<>();
        for (ChannelRefundSnapshot refund : refunds) {
            if (refund.merchantRefundNo() != null) {
                indexed.put(refund.merchantRefundNo(), refund);
            }
        }
        return indexed;
    }

    private void reconcilePayments(Map<String, MockPayReconCorePayment> corePayments,
                                   Map<String, ChannelPaymentSnapshot> channelPayments,
                                   Cutover cutover, Findings findings) {
        for (ChannelPaymentSnapshot channelPayment : channelPayments.values()) {
            MockPayReconCorePayment core = corePayments.get(channelPayment.merchantPaymentNo());
            if (core == null) {
                findings.paymentMissingCore.add(entry(
                        "paymentNo", channelPayment.merchantPaymentNo(),
                        "channelPaymentNo", channelPayment.channelPaymentNo(),
                        "channelStatus", channelPayment.status(),
                        "amountCents", channelPayment.amountCents(),
                        "reason", "CORE_PAYMENT_ABSENT"));
                continue;
            }
            comparePayment(core, channelPayment, findings);
        }
        for (MockPayReconCorePayment core : corePayments.values()) {
            if (channelPayments.containsKey(core.paymentNo())) {
                continue;
            }
            if (core.channelPaymentNo() != null) {
                if ("SUCCEEDED".equals(core.status())) {
                    findings.paymentSuccessMismatch.add(entry(
                            "paymentNo", core.paymentNo(),
                            "channelPaymentNo", core.channelPaymentNo(),
                            "coreStatus", core.status(),
                            "channelStatus", null,
                            "reason", "CHANNEL_PAYMENT_MISSING"));
                }
                continue;
            }
            if (core.createdAt() != null && core.createdAt().isBefore(cutover.at())) {
                findings.legacyPaymentCount++;
                addSample(findings.legacyPayments, LEGACY_DETAIL_LIMIT, entry(
                        "paymentNo", core.paymentNo(),
                        "status", core.status(),
                        "amountCents", core.amountCents(),
                        "createdAt", core.createdAt()));
                continue;
            }
            if ("SUCCEEDED".equals(core.status())) {
                findings.paymentUnlinkedAfterCutover.add(entry(
                        "paymentNo", core.paymentNo(),
                        "status", core.status(),
                        "amountCents", core.amountCents(),
                        "createdAt", core.createdAt(),
                        "cutoverAt", cutover.at().toString(),
                        "reason", "CORE_PAYMENT_SUCCEEDED_WITHOUT_CHANNEL_LINK"));
            }
        }
    }

    private static void comparePayment(MockPayReconCorePayment core,
                                       ChannelPaymentSnapshot channel,
                                       Findings findings) {
        if (core.amountCents() != channel.amountCents()) {
            findings.paymentAmountMismatch.add(entry(
                    "paymentNo", core.paymentNo(),
                    "channelPaymentNo", channel.channelPaymentNo(),
                    "coreAmountCents", core.amountCents(),
                    "channelAmountCents", channel.amountCents(),
                    "reason", "AMOUNT_MISMATCH"));
        }
        boolean coreSucceeded = "SUCCEEDED".equals(core.status());
        boolean channelPaid = "PAID".equals(channel.status());
        if (coreSucceeded != channelPaid) {
            findings.paymentSuccessMismatch.add(entry(
                    "paymentNo", core.paymentNo(),
                    "channelPaymentNo", channel.channelPaymentNo(),
                    "coreStatus", core.status(),
                    "channelStatus", channel.status(),
                    "reason", coreSucceeded ? "CORE_SUCCEEDED_CHANNEL_NOT_PAID"
                            : "CHANNEL_PAID_CORE_NOT_SUCCEEDED"));
        }
        if (coreSucceeded && channelPaid
                && !Objects.equals(core.externalTxnId(), channel.externalTxnId())) {
            findings.paymentSuccessTxnMismatch.add(entry(
                    "paymentNo", core.paymentNo(),
                    "channelPaymentNo", channel.channelPaymentNo(),
                    "coreExternalTxnId", core.externalTxnId(),
                    "channelExternalTxnId", channel.externalTxnId()));
        }
    }

    private void reconcileRefunds(Map<String, MockPayReconCoreRefund> coreRefunds,
                                  Map<String, ChannelRefundSnapshot> channelRefunds,
                                  Cutover cutover, Findings findings) {
        for (ChannelRefundSnapshot channelRefund : channelRefunds.values()) {
            MockPayReconCoreRefund core = coreRefunds.get(channelRefund.merchantRefundNo());
            if (core == null) {
                findings.refundMissingCore.add(entry(
                        "refundNo", channelRefund.merchantRefundNo(),
                        "channelRefundNo", channelRefund.channelRefundNo(),
                        "channelPaymentNo", channelRefund.channelPaymentNo(),
                        "channelStatus", channelRefund.status(),
                        "amountCents", channelRefund.amountCents(),
                        "reason", "CORE_REFUND_ABSENT"));
                continue;
            }
            compareRefund(core, channelRefund, findings);
        }
        for (MockPayReconCoreRefund core : coreRefunds.values()) {
            if (channelRefunds.containsKey(core.refundNo())) {
                continue;
            }
            if (core.channelRefundNo() != null) {
                findings.refundStateMismatch.add(entry(
                        "refundNo", core.refundNo(),
                        "channelRefundNo", core.channelRefundNo(),
                        "channelPaymentNo", null,
                        "coreStatus", core.status(),
                        "channelStatus", null,
                        "reason", "CHANNEL_REFUND_MISSING"));
                continue;
            }
            if (core.createdAt() != null && core.createdAt().isBefore(cutover.at())) {
                findings.legacyRefundCount++;
                addSample(findings.legacyRefunds, LEGACY_DETAIL_LIMIT, entry(
                        "refundNo", core.refundNo(),
                        "status", core.status(),
                        "amountCents", core.amountCents(),
                        "createdAt", core.createdAt()));
                continue;
            }
            if ("SUCCEEDED".equals(core.status())) {
                findings.refundUnlinkedAfterCutover.add(entry(
                        "refundNo", core.refundNo(),
                        "status", core.status(),
                        "amountCents", core.amountCents(),
                        "createdAt", core.createdAt(),
                        "cutoverAt", cutover.at().toString(),
                        "reason", "CORE_REFUND_SUCCEEDED_WITHOUT_CHANNEL_LINK"));
            }
        }
    }

    private static void compareRefund(MockPayReconCoreRefund core,
                                      ChannelRefundSnapshot channel,
                                      Findings findings) {
        if (core.amountCents() != channel.amountCents()) {
            findings.refundAmountMismatch.add(entry(
                    "refundNo", core.refundNo(),
                    "channelRefundNo", channel.channelRefundNo(),
                    "coreAmountCents", core.amountCents(),
                    "channelAmountCents", channel.amountCents(),
                    "reason", "AMOUNT_MISMATCH"));
        }
        String reason = refundStateReason(core.status(), channel.status());
        if (reason != null) {
            findings.refundStateMismatch.add(entry(
                    "refundNo", core.refundNo(),
                    "channelRefundNo", channel.channelRefundNo(),
                    "channelPaymentNo", channel.channelPaymentNo(),
                    "coreStatus", core.status(),
                    "channelStatus", channel.status(),
                    "reason", reason));
        }
    }

    private static String refundStateReason(String coreStatus, String channelStatus) {
        if ("SUCCEEDED".equals(channelStatus)) {
            return "SUCCEEDED".equals(coreStatus) ? null
                    : "CHANNEL_SUCCEEDED_CORE_NOT_SUCCEEDED";
        }
        if ("SUCCEEDED".equals(coreStatus)) {
            return "CORE_SUCCEEDED_CHANNEL_NOT_SUCCEEDED";
        }
        if ("FAILED".equals(channelStatus)) {
            if ("PROCESSING".equals(coreStatus) || "UNKNOWN".equals(coreStatus)) {
                return "CHANNEL_FAILED_CORE_STILL_ACTIVE";
            }
            return null;
        }
        if ("FAILED".equals(coreStatus)) {
            return "CORE_FAILED_CHANNEL_STILL_PROCESSING";
        }
        return null;
    }

    private void reconcileCallbacks(ChannelData data,
                                    Map<String, MockPayReconCorePayment> corePayments,
                                    Map<String, ChannelPaymentSnapshot> channelPayments,
                                    List<MockPayReconCoreCallback> coreCallbacks,
                                    Map<String, MockPayReconCoreCallback> callbacksByKey,
                                    Findings findings) {
        for (ChannelCallbackDeliverySnapshot delivery : data.callbacks()) {
            if (!"DELIVERED".equals(delivery.status())) {
                continue;
            }
            if (!callbackDeliveryApplies(delivery, corePayments, channelPayments)) {
                continue;
            }
            MockPayReconCoreCallback core = callbacksByKey.get(
                    callbackKey(delivery.paymentNo(), delivery.externalTxnId()));
            if (core == null) {
                findings.callbackMissing.add(entry(
                        "deliveryId", delivery.id(),
                        "eventId", delivery.eventId(),
                        "eventType", delivery.eventType(),
                        "paymentNo", delivery.paymentNo(),
                        "externalTxnId", delivery.externalTxnId(),
                        "channelPayloadSha256", delivery.payloadSha256(),
                        "reason", "CORE_CALLBACK_MISSING"));
                continue;
            }
            if (!Objects.equals(core.payloadSha256(), delivery.payloadSha256())) {
                findings.callbackMissing.add(entry(
                        "deliveryId", delivery.id(),
                        "eventId", delivery.eventId(),
                        "eventType", delivery.eventType(),
                        "paymentNo", delivery.paymentNo(),
                        "externalTxnId", delivery.externalTxnId(),
                        "coreCallbackId", core.id(),
                        "corePayloadSha256", core.payloadSha256(),
                        "channelPayloadSha256", delivery.payloadSha256(),
                        "reason", "PAYLOAD_SHA_MISMATCH"));
            }
            if (!"PROCESSED".equals(core.status())) {
                findings.callbackNotProcessed.add(entry(
                        "deliveryId", delivery.id(),
                        "eventId", delivery.eventId(),
                        "eventType", delivery.eventType(),
                        "paymentNo", delivery.paymentNo(),
                        "externalTxnId", delivery.externalTxnId(),
                        "coreCallbackId", core.id(),
                        "coreStatus", core.status(),
                        "attemptCount", core.attemptCount(),
                        "lastError", core.lastError(),
                        "reason", "CORE_CALLBACK_NOT_PROCESSED"));
            }
        }
        collectDeadCallbacks(data, coreCallbacks, findings);
        collectCrossPaymentCallbacks(data, findings);
        collectDuplicateDeliveries(data, findings);
    }

    private static boolean callbackDeliveryApplies(
            ChannelCallbackDeliverySnapshot delivery,
            Map<String, MockPayReconCorePayment> corePayments,
            Map<String, ChannelPaymentSnapshot> channelPayments) {
        if (delivery.paymentNo() == null) {
            return true;
        }
        if (channelPayments.containsKey(delivery.paymentNo())) {
            return true;
        }
        MockPayReconCorePayment core = corePayments.get(delivery.paymentNo());
        if (core == null) {
            return true;
        }
        return core.channelPaymentNo() != null;
    }

    private void collectDeadCallbacks(ChannelData data,
                                      List<MockPayReconCoreCallback> coreCallbacks,
                                      Findings findings) {
        Map<String, DeadCallback> dead = new TreeMap<>();
        for (ChannelCallbackDeliverySnapshot delivery : data.callbacks()) {
            if (!"DEAD".equals(delivery.status())) {
                continue;
            }
            String key = callbackKey(delivery.paymentNo(), delivery.externalTxnId());
            DeadCallback finding = dead.computeIfAbsent(key,
                    ignored -> new DeadCallback(delivery.paymentNo(), delivery.externalTxnId()));
            finding.delivery = delivery;
        }
        for (MockPayReconCoreCallback callback : coreCallbacks) {
            if (!"DEAD".equals(callback.status())) {
                continue;
            }
            String key = callbackKey(callback.paymentNo(), callback.externalTxnId());
            DeadCallback finding = dead.computeIfAbsent(key,
                    ignored -> new DeadCallback(callback.paymentNo(), callback.externalTxnId()));
            finding.callback = callback;
        }
        for (DeadCallback finding : dead.values()) {
            String reason = finding.delivery != null && finding.callback != null ? "BOTH_DEAD"
                    : finding.delivery != null ? "CHANNEL_DELIVERY_DEAD" : "CORE_CALLBACK_DEAD";
            findings.callbackDead.add(entry(
                    "eventId", finding.delivery == null ? null : finding.delivery.eventId(),
                    "paymentNo", finding.paymentNo,
                    "externalTxnId", finding.externalTxnId,
                    "channelDeliveryId", finding.delivery == null ? null : finding.delivery.id(),
                    "channelDeliveryStatus",
                    finding.delivery == null ? null : finding.delivery.status(),
                    "channelAttemptCount",
                    finding.delivery == null ? null : finding.delivery.attemptCount(),
                    "coreCallbackId", finding.callback == null ? null : finding.callback.id(),
                    "coreStatus", finding.callback == null ? null : finding.callback.status(),
                    "coreAttemptCount",
                    finding.callback == null ? null : finding.callback.attemptCount(),
                    "coreLastError", finding.callback == null ? null : finding.callback.lastError(),
                    "reason", reason));
        }
    }

    private void collectCrossPaymentCallbacks(ChannelData data, Findings findings) {
        Map<String, CrossPayment> cross = new TreeMap<>();
        for (MockPayReconCrossPayment row : mapper.listCrossPaymentCallbacks()) {
            if (row.externalTxnId() == null) {
                continue;
            }
            CrossPayment finding = cross.computeIfAbsent(row.externalTxnId(),
                    CrossPayment::new);
            finding.corePaymentNos.addAll(splitPaymentNos(row.paymentNos()));
        }
        Map<String, Set<String>> channelTxnPayments = new TreeMap<>();
        for (ChannelPaymentSnapshot payment : data.payments()) {
            if (payment.externalTxnId() != null && payment.merchantPaymentNo() != null) {
                channelTxnPayments.computeIfAbsent(payment.externalTxnId(),
                        ignored -> new TreeSet<>()).add(payment.merchantPaymentNo());
            }
        }
        for (ChannelCallbackDeliverySnapshot delivery : data.callbacks()) {
            if (delivery.externalTxnId() != null && delivery.paymentNo() != null) {
                channelTxnPayments.computeIfAbsent(delivery.externalTxnId(),
                        ignored -> new TreeSet<>()).add(delivery.paymentNo());
            }
        }
        for (Map.Entry<String, Set<String>> entry : channelTxnPayments.entrySet()) {
            if (entry.getValue().size() > 1) {
                CrossPayment finding = cross.computeIfAbsent(entry.getKey(),
                        CrossPayment::new);
                finding.channelPaymentNos.addAll(entry.getValue());
            }
        }
        for (CrossPayment finding : cross.values()) {
            if (finding.corePaymentNos.isEmpty() && finding.channelPaymentNos.isEmpty()) {
                continue;
            }
            findings.callbackCrossPayment.add(entry(
                    "externalTxnId", finding.externalTxnId,
                    "corePaymentNos", new ArrayList<>(finding.corePaymentNos),
                    "channelPaymentNos", new ArrayList<>(finding.channelPaymentNos),
                    "reason", "EXTERNAL_TXN_LINKED_TO_MULTIPLE_PAYMENTS"));
        }
    }

    private void collectDuplicateDeliveries(ChannelData data, Findings findings) {
        Map<String, List<ChannelCallbackDeliverySnapshot>> deliveredByEvent =
                new LinkedHashMap<>();
        for (ChannelCallbackDeliverySnapshot delivery : data.callbacks()) {
            if (!"DELIVERED".equals(delivery.status()) || delivery.eventId() == null) {
                continue;
            }
            deliveredByEvent.computeIfAbsent(delivery.eventId(), ignored -> new ArrayList<>())
                    .add(delivery);
        }
        for (Map.Entry<String, List<ChannelCallbackDeliverySnapshot>> entry :
                deliveredByEvent.entrySet()) {
            List<ChannelCallbackDeliverySnapshot> deliveries = entry.getValue();
            if (deliveries.size() <= 1) {
                continue;
            }
            findings.duplicateDeliveryEventCount++;
            if (findings.duplicateDeliveries.size() >= DUPLICATE_DETAIL_LIMIT) {
                continue;
            }
            ChannelCallbackDeliverySnapshot first = deliveries.get(0);
            List<Long> deliveryIds = new ArrayList<>();
            for (ChannelCallbackDeliverySnapshot delivery : deliveries) {
                deliveryIds.add(delivery.id());
            }
            findings.duplicateDeliveries.add(entry(
                    "eventId", entry.getKey(),
                    "paymentNo", first.paymentNo(),
                    "externalTxnId", first.externalTxnId(),
                    "deliveredCount", deliveries.size(),
                    "deliveryIds", deliveryIds,
                    "allowed", true));
        }
    }

    private static List<MockPayReconCheck> buildChecks(Findings findings) {
        List<MockPayReconCheck> checks = new ArrayList<>();
        checks.add(countCheck("paymentMissingCore", findings.paymentMissingCore));
        checks.add(countCheck("paymentAmountMismatch", findings.paymentAmountMismatch));
        checks.add(countCheck("paymentSuccessMismatch", findings.paymentSuccessMismatch));
        checks.add(countCheck("paymentSuccessTxnMismatch", findings.paymentSuccessTxnMismatch));
        checks.add(countCheck("paymentUnlinkedAfterCutover",
                findings.paymentUnlinkedAfterCutover));
        checks.add(infoCheck("legacyPaymentsIgnored", findings.legacyPaymentCount,
                findings.legacyPayments));
        checks.add(countCheck("refundMissingCore", findings.refundMissingCore));
        checks.add(countCheck("refundAmountMismatch", findings.refundAmountMismatch));
        checks.add(countCheck("refundStateMismatch", findings.refundStateMismatch));
        checks.add(countCheck("refundUnlinkedAfterCutover", findings.refundUnlinkedAfterCutover));
        checks.add(infoCheck("legacyRefundsIgnored", findings.legacyRefundCount,
                findings.legacyRefunds));
        checks.add(countCheck("callbackMissing", findings.callbackMissing));
        checks.add(countCheck("callbackNotProcessed", findings.callbackNotProcessed));
        checks.add(countCheck("callbackDead", findings.callbackDead));
        checks.add(countCheck("callbackCrossPayment", findings.callbackCrossPayment));
        checks.add(infoCheck("callbackDuplicateDeliveries",
                findings.duplicateDeliveryEventCount, findings.duplicateDeliveries));
        return checks;
    }

    private static MockPayReconCheck countCheck(String name,
                                                List<Map<String, Object>> detail) {
        return new MockPayReconCheck(name, detail.isEmpty(), (long) detail.size(), 0L, detail);
    }

    private static MockPayReconCheck infoCheck(String name, long count,
                                               List<Map<String, Object>> detail) {
        return new MockPayReconCheck(name, true, count, INFORMATIONAL, detail);
    }

    private static MockPayReconCheck channelFailureCheck(PaymentChannelException error) {
        Map<String, Object> detail = entry(
                "kind", error.kind().name(),
                "message", error.getMessage() == null ? "" : error.getMessage(),
                "httpStatus", error.httpStatus());
        return new MockPayReconCheck("channelCall", false, error.kind().name(), "SUCCESS",
                List.of(detail));
    }

    private static String callbackKey(String paymentNo, String externalTxnId) {
        return paymentNo + '\u0000' + externalTxnId;
    }

    private static List<String> splitPaymentNos(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return result;
        }
        for (String part : value.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static void addSample(List<Map<String, Object>> samples, int limit,
                                  Map<String, Object> sample) {
        if (samples.size() < limit) {
            samples.add(sample);
        }
    }

    private static Map<String, Object> entry(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            map.put(String.valueOf(keyValues[index]), keyValues[index + 1]);
        }
        return map;
    }

    private record Cutover(LocalDateTime at, String source) {
    }

    private record ChannelData(List<ChannelPaymentSnapshot> payments,
                               List<ChannelRefundSnapshot> refunds,
                               List<ChannelCallbackDeliverySnapshot> callbacks) {
    }

    private static final class DeadCallback {
        private final String paymentNo;
        private final String externalTxnId;
        private ChannelCallbackDeliverySnapshot delivery;
        private MockPayReconCoreCallback callback;

        private DeadCallback(String paymentNo, String externalTxnId) {
            this.paymentNo = paymentNo;
            this.externalTxnId = externalTxnId;
        }
    }

    private static final class CrossPayment {
        private final String externalTxnId;
        private final Set<String> corePaymentNos = new TreeSet<>();
        private final Set<String> channelPaymentNos = new TreeSet<>();

        private CrossPayment(String externalTxnId) {
            this.externalTxnId = externalTxnId;
        }
    }

    private static final class Findings {
        private final List<Map<String, Object>> paymentMissingCore = new ArrayList<>();
        private final List<Map<String, Object>> paymentAmountMismatch = new ArrayList<>();
        private final List<Map<String, Object>> paymentSuccessMismatch = new ArrayList<>();
        private final List<Map<String, Object>> paymentSuccessTxnMismatch = new ArrayList<>();
        private final List<Map<String, Object>> paymentUnlinkedAfterCutover = new ArrayList<>();
        private final List<Map<String, Object>> legacyPayments = new ArrayList<>();
        private int legacyPaymentCount;
        private final List<Map<String, Object>> refundMissingCore = new ArrayList<>();
        private final List<Map<String, Object>> refundAmountMismatch = new ArrayList<>();
        private final List<Map<String, Object>> refundStateMismatch = new ArrayList<>();
        private final List<Map<String, Object>> refundUnlinkedAfterCutover = new ArrayList<>();
        private final List<Map<String, Object>> legacyRefunds = new ArrayList<>();
        private int legacyRefundCount;
        private final List<Map<String, Object>> callbackMissing = new ArrayList<>();
        private final List<Map<String, Object>> callbackNotProcessed = new ArrayList<>();
        private final List<Map<String, Object>> callbackDead = new ArrayList<>();
        private final List<Map<String, Object>> callbackCrossPayment = new ArrayList<>();
        private final List<Map<String, Object>> duplicateDeliveries = new ArrayList<>();
        private int duplicateDeliveryEventCount;
    }
}
