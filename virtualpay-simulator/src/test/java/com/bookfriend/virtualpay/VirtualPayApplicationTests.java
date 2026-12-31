package com.bookfriend.virtualpay;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Boots the simulator against its own MySQL test schema and verifies Flyway + actuator wiring. */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class VirtualPayApplicationTests {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void flywayCreatesChannelOwnedTables() {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()", String.class);
        assertThat(tables)
                .contains(
                        "vp_apps",
                        "vp_platform_keys",
                        "vp_trades",
                        "vp_refund_trades",
                        "vp_notify_tasks",
                        "vp_nonces",
                        "vp_bills");
    }

    @Test
    void duplicateOutTradeNoIsRejectedPerApp() {
        String sql = "INSERT INTO vp_trades (trade_no, app_id, out_trade_no, amount_fen, subject, notify_url, "
                + "status, expire_at, created_at) VALUES (?, 'bf_gateway', 'ord_dup', 100, 'pack', "
                + "'http://127.0.0.1/cb', 'CREATED', NOW(3), NOW(3))";
        jdbc.update(sql, "vp_test_trade_1");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(sql, "vp_test_trade_2"))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        } finally {
            jdbc.update("DELETE FROM vp_trades WHERE app_id = 'bf_gateway' AND out_trade_no = 'ord_dup'");
        }
    }
}
