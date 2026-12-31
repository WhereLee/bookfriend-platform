package com.bookfriend.virtualpay.config;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Local-only seed: a SIGNED agreement matching the gateway demo reader's seeded subscription. */
@Component
@ConditionalOnProperty(prefix = "bf.virtualpay.dev-seed", name = "enabled", havingValue = "true")
public class DevAgreementSeed implements ApplicationRunner {

    static final String DEMO_AGREEMENT_NO = "vpa_seed_reader";
    static final String DEMO_OUT_USER_ID = "seed-reader";

    private final JdbcTemplate jdbc;
    private final String appId;
    private final Clock clock;

    public DevAgreementSeed(
            JdbcTemplate jdbc, @Value("${bf.virtualpay.auth.app-id:bf_gateway}") String appId, Clock clock) {
        this.jdbc = jdbc;
        this.appId = appId;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        Instant now = clock.instant();
        jdbc.update(
                "INSERT IGNORE INTO vp_agreements (agreement_no, app_id, out_user_id, status, created_at, cancelled_at) "
                        + "VALUES (?, ?, ?, 'SIGNED', ?, NULL)",
                DEMO_AGREEMENT_NO,
                appId,
                DEMO_OUT_USER_ID,
                Timestamp.from(now));
    }
}
