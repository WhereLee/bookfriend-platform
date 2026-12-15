package com.bookfriend.foundation.core.recon;

import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class MockPayReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(MockPayReconciliationJob.class);
    private static final String DAILY_LOCK = "bookfriend.mockpay.recon.daily";

    private final MockPayReconciliationService recon;
    private final DataSource dataSource;
    private final MeterRegistry metrics;

    public MockPayReconciliationJob(MockPayReconciliationService recon, DataSource dataSource,
                                    MeterRegistry metrics) {
        this.recon = recon;
        this.dataSource = dataSource;
        this.metrics = metrics;
    }

    @Scheduled(cron = "${bookfriend.mockpay-recon.cron:0 30 2 * * *}")
    public void daily() {
        try (Connection connection = dataSource.getConnection()) {
            if (!acquireDailyLock(connection)) {
                metrics.counter("mockpay_recon_daily_skipped_lock_total").increment();
                log.info("mockpay recon daily skipped because another instance holds the lock");
                return;
            }
            try {
                recon.run("daily");
            } catch (RuntimeException error) {
                metrics.counter("mockpay_recon_run_total", "status", "ERROR").increment();
                log.error("mockpay recon daily run failed error={}",
                        error.getClass().getSimpleName(), error);
            } finally {
                releaseDailyLock(connection);
            }
        } catch (SQLException error) {
            metrics.counter("mockpay_recon_run_total", "status", "ERROR").increment();
            log.error("mockpay recon daily lock failed error={}",
                    error.getClass().getSimpleName(), error);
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
}
