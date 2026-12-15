package com.bookfriend.foundation.core.recon;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReconService {

    private final ReconMapper recon;
    private final MeterRegistry metrics;
    private final Clock clock;

    public ReconService(ReconMapper recon, MeterRegistry metrics, Clock clock) {
        this.recon = recon;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Transactional
    public Report run(String scope) {
        List<Check> checks = new ArrayList<>();
        checks.add(new Check("tokenEntriesBalanced", recon.tokenImbalance(), 0));
        checks.add(new Check("payEntriesBalanced", recon.payImbalance(), 0));
        checks.add(new Check("userCreditLiability", recon.tokenBalance("USER_CREDIT"),
                recon.availableTotal()));
        checks.add(new Check("userFrozenLiability", recon.tokenBalance("USER_FROZEN"),
                recon.frozenTotal()));
        long available = recon.availableTotal();
        long frozen = recon.frozenTotal();
        checks.add(new Check("creditLotConsistency", recon.lotRemaining(), available + frozen));
        checks.add(new Check("salesPayable", recon.payCreditMinusDebit("SALES_PAYABLE"),
                recon.paymentsSucceeded() - recon.refundsSucceeded()));
        checks.add(new Check("settledReservationUsage", recon.settledUsages(),
                recon.settledReservations()));
        checks.add(new Check("tokenTxnsBalanced", recon.tokenTxnImbalanceCount(), 0));
        checks.add(new Check("payTxnsBalanced", recon.payTxnImbalanceCount(), 0));
        checks.add(new Check("userCreditLedgerConsistency",
                recon.userCreditLedgerMismatchCount(), 0));
        checks.add(new Check("userFrozenLedgerConsistency",
                recon.userFrozenLedgerMismatchCount(), 0));
        checks.add(new Check("userCreditLotConsistency", recon.userLotMismatchCount(), 0));
        checks.add(new Check("usageDetailConsistency", recon.usageDetailMismatchCount(), 0));
        checks.add(new Check("duplicateReservationUsage",
                recon.duplicateReservationUsageCount(), 0));
        boolean ok = checks.stream().allMatch(Check::ok);
        if (!ok) {
            metrics.counter("recon_mismatch_total").increment();
        }
        String diffJson = toJson(checks);
        LocalDateTime now = LocalDateTime.now(clock);
        recon.insert(now, scope, diffJson, ok ? "OK" : "MISMATCH");
        return new Report(recon.lastInsertId(), now, scope, ok ? "OK" : "MISMATCH", diffJson);
    }

    @Transactional
    @Scheduled(cron = "${bookfriend.recon.cron:0 0 2 * * *}")
    public void daily() {
        run("daily");
    }

    public String latestStatus() {
        return recon.latestStatus();
    }

    private static String toJson(List<Check> checks) {
        StringBuilder json = new StringBuilder("{\"checks\":[");
        for (int index = 0; index < checks.size(); index++) {
            Check check = checks.get(index);
            if (index > 0) {
                json.append(',');
            }
            json.append("{\"name\":\"").append(check.name()).append("\",\"ok\":")
                    .append(check.ok()).append(",\"actual\":").append(check.actual())
                    .append(",\"expected\":").append(check.expected()).append('}');
        }
        return json.append("]}").toString();
    }

    public record Check(String name, long actual, long expected) {
        boolean ok() {
            return actual == expected;
        }
    }

    public record Report(long id, LocalDateTime runAt, String scope, String status,
                         String diffJson) {
    }
}
