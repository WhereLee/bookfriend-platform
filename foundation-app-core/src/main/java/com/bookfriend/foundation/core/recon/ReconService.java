package com.bookfriend.foundation.core.recon;

import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReconService {

    private static final String DAILY_LOCK = "bookfriend.recon.daily";

    private final ReconMapper recon;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final DataSource dataSource;
    private final TransactionTemplate transaction;

    public ReconService(ReconMapper recon, MeterRegistry metrics, Clock clock,
                        DataSource dataSource, PlatformTransactionManager transactionManager) {
        this.recon = recon;
        this.metrics = metrics;
        this.clock = clock;
        this.dataSource = dataSource;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public Report run(String scope) {
        return transaction.execute(status -> runInternal(scope));
    }

    @Scheduled(cron = "${bookfriend.recon.cron:0 0 2 * * *}")
    public void daily() {
        try (Connection connection = dataSource.getConnection()) {
            if (!acquireDailyLock(connection)) {
                metrics.counter("recon_daily_skipped_lock_total").increment();
                return;
            }
            try {
                transaction.executeWithoutResult(status -> runInternal("daily"));
            } finally {
                releaseDailyLock(connection);
            }
        } catch (SQLException error) {
            throw new IllegalStateException("recon daily lock failed", error);
        }
    }

    private boolean acquireDailyLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            statement.setString(1, DAILY_LOCK);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getInt(1) == 1;
            }
        }
    }

    private void releaseDailyLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, DAILY_LOCK);
            statement.executeQuery();
        }
    }

    private Report runInternal(String scope) {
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
        checks.add(new Check("unscopedLedgerTransactions", recon.unscopedLedgerTxnCount(), 0));
        checks.add(new Check("usageUserScoped", recon.unscopedUsageCount(), 0));
        checks.add(new Check("refundClawConsistency", recon.refundClawMismatchCount(), 0));
        checks.add(new Check("userCreditLedgerConsistency",
                recon.userCreditLedgerMismatchCount(), 0));
        checks.add(new Check("userFrozenLedgerConsistency",
                recon.userFrozenLedgerMismatchCount(), 0));
        checks.add(new Check("userCreditLotConsistency", recon.userLotMismatchCount(), 0));
        checks.add(new Check("creditLotStatusConsistency", recon.lotStatusMismatchCount(), 0));
        checks.add(new Check("orderPaymentLedgerConsistency",
                recon.orderPaymentLedgerMismatchCount(), 0));
        checks.add(new Check("usageDetailConsistency", recon.usageDetailMismatchCount(), 0));
        checks.add(new Check("usagePriceConsistency", recon.usagePriceMismatchCount(), 0));
        checks.add(new Check("unbilledWriteOffConsistency",
                recon.unbilledWriteOffMismatchCount(), 0));
        checks.add(new Check("reservationUsagePricingConsistency",
                recon.reservationUsagePricingMismatchCount(), 0));
        checks.add(new Check("duplicateReservationUsage",
                recon.duplicateReservationUsageCount(), 0));
        LocalDateTime unreportedCutoff = LocalDateTime.now(clock).minusMinutes(10);
        checks.add(new Check("expiredUnreportedReservations",
                recon.expiredUnreportedReservationCount(unreportedCutoff), 0));
        boolean ok = checks.stream().allMatch(Check::ok);
        if (!ok) {
            metrics.counter("recon_mismatch_total").increment();
        }
        String diffJson = toJson(checks);
        LocalDateTime now = LocalDateTime.now(clock);
        recon.insert(now, scope, diffJson, ok ? "OK" : "MISMATCH");
        return new Report(recon.lastInsertId(), now, scope, ok ? "OK" : "MISMATCH", diffJson);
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
