package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.recon.ReconService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.service.QuotaExceptions;
import com.bookfriend.foundation.quota.service.QuotaExposureService;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class QuotaCreditFlowIT {

    static final Path UPLOAD_DIR;
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final AtomicLong LOT_SEQ = new AtomicLong(970000);

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-quota-credit-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private AccountService accounts;

    @Autowired
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private RefundService refundService;

    @Autowired
    private FulfillmentService fulfillment;

    @Autowired
    private QuotaService quota;

    @Autowired
    private QuotaExposureService exposure;

    @Autowired
    private WalletService wallet;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private ReconService recon;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private Clock clock;

    @Test
    void fullFreezeRejectsReserveWhenAvailableCreditsAreInsufficient() {
        User user = accounts.register(uniqueUser(), "Password123", "fullfreeze");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(user.id(), LOT_SEQ.incrementAndGet(), 50, now));

        assertThrows(WalletExceptions.InsufficientCreditsException.class,
                () -> quota.reserve(user.id(), "ff-session", "ff-msg-1", "chat", 80));
        assertEquals(50, wallet.account(user.id()).availableCredits());
        assertEquals(0, wallet.account(user.id()).frozenCredits());
        assertEquals(0L, count("SELECT COUNT(*) FROM qt_reservations WHERE user_id = ?", user.id()));

        Reservation reservation = quota.reserve(user.id(), "ff-session", "ff-msg-2", "chat", 50);
        assertEquals(50, reservation.reservedCredits());
        assertEquals(0, wallet.account(user.id()).availableCredits());
        assertEquals(50, wallet.account(user.id()).frozenCredits());
        quota.release(reservation.reservationNo());
    }

    @Test
    void postpaidCreditLimitDefaultsToZeroAdminUpdatesItAndOverLimitIsRejected() throws Exception {
        String admin = tokenFor(uniqueUser(), "ADMIN");
        String userToken = tokenFor(uniqueUser(), null);
        User user = accounts.register(uniqueUser(), "Password123", "limituser");
        LocalDateTime now = LocalDateTime.now(clock);
        double rejectedBefore = counterTotal("quota_credit_limit_rejected_total");

        assertThrows(QuotaExceptions.CreditLimitExceededException.class,
                () -> quota.settle(user.id(), postpaid("limit-job-1", 30_000, 15_000, now)));
        assertEquals(rejectedBefore + 1, counterTotal("quota_credit_limit_rejected_total"), 0.0001);
        assertEquals(0L, count("SELECT COUNT(*) FROM qt_usages WHERE user_id = ?", user.id()));

        mvc.perform(put("/api/admin/quota/credit-limits/" + user.id())
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"creditLimitCredits\":100,\"reason\":\"first credit\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.creditLimitCredits").value(100))
                .andExpect(jsonPath("$.defaultLimit").value(false));
        mvc.perform(get("/api/admin/quota/credit-limits/" + user.id())
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/quota/credit-limits/" + user.id())
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"creditLimitCredits\":10}"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/quota/credit-limits/" + user.id())
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"creditLimitCredits\":-1}"))
                .andExpect(status().isUnprocessableEntity());

        var first = quota.settle(user.id(), postpaid("limit-job-1", 30_000, 15_000, now));
        assertEquals(60, first.unbilledCredits());
        assertThrows(QuotaExceptions.CreditLimitExceededException.class,
                () -> quota.settle(user.id(), postpaid("limit-job-2", 50_000, 0, now)));
        assertEquals(0L, count("""
                SELECT COUNT(*) FROM qt_usages WHERE reservation_no = 'postpaid:limit-job-2'
                """));

        mvc.perform(put("/api/admin/quota/credit-limits/" + user.id())
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"creditLimitCredits\":150,\"reason\":\"raise credit\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.creditLimitCredits").value(150));
        var second = quota.settle(user.id(), postpaid("limit-job-2", 50_000, 0, now));
        assertEquals(50, second.unbilledCredits());
        assertEquals(110L, count("""
                SELECT COALESCE(SUM(unbilled_credits), 0) FROM qt_usages WHERE user_id = ?
                """, user.id()));
        assertEquals(2L, count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'CREDIT_LIMIT_SET' AND target_id = ?
                """, user.id()));
        mvc.perform(get("/api/admin/quota/credit-limits/" + user.id())
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.creditLimitCredits").value(150));
    }

    @Test
    void unbilledBlocksRefundUntilWrittenOffWithIdempotentAuditAndRecon() throws Exception {
        String admin = tokenFor(uniqueUser(), "ADMIN");
        User user = accounts.register(uniqueUser(), "Password123", "refundguard");
        Product pack = products.create("qc-guard-" + SEQ.incrementAndGet(), "写核销包", 100, 100);
        Order order = orders.create(user.id(), pack.id(), 1, "qc-guard-order-" + SEQ.incrementAndGet());
        paymentService.pay(user.id(), order.id(), "qc-guard-pay-" + SEQ.incrementAndGet());
        awaitFulfilled(order.id());
        LocalDateTime now = LocalDateTime.now(clock);
        String postpaidNo = "postpaid:guard-" + SEQ.incrementAndGet();
        insertUnbilledUsage(user.id(), postpaidNo, 60, now);

        PaymentExceptions.RefundNotAllowedException blocked = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(user.id(), order.id(), null, "guard",
                        "qc-guard-rk-" + SEQ.incrementAndGet()));
        assertTrue(blocked.getMessage().contains("未结清的超额用量"));
        assertTrue(blocked.getMessage().contains("60"));
        assertEquals(0L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", order.id()));

        String firstBatch = "qc-wo-" + SEQ.incrementAndGet();
        String firstBody = "{\"batchKey\":\"" + firstBatch + "\",\"userId\":" + user.id()
                + ",\"amountCredits\":20,\"reason\":\"partial write-off\"}";
        String userToken = loginToken(user.username());
        mvc.perform(post("/api/admin/quota/unbilled/adjustments")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON).content(firstBody))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/quota/unbilled")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/quota/unbilled/adjustments")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content(firstBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(true))
                .andExpect(jsonPath("$.amountCredits").value(20));
        mvc.perform(post("/api/admin/quota/unbilled/adjustments")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content(firstBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(false));
        String changedBody = firstBody.replace("\"amountCredits\":20", "\"amountCredits\":30");
        mvc.perform(post("/api/admin/quota/unbilled/adjustments")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content(changedBody))
                .andExpect(status().isConflict());
        var partial = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits, written_off_credits
                FROM qt_usages WHERE reservation_no = ?
                """, postpaidNo);
        assertEquals(0L, ((Number) partial.get("actual_credits")).longValue());
        assertEquals(40L, ((Number) partial.get("unbilled_credits")).longValue());
        assertEquals(20L, ((Number) partial.get("written_off_credits")).longValue());

        String secondBatch = "qc-wo-all-" + SEQ.incrementAndGet();
        mvc.perform(post("/api/admin/quota/unbilled/adjustments")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"batchKey\":\"" + secondBatch + "\",\"userId\":" + user.id()
                                + ",\"reason\":\"remaining write-off\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(true))
                .andExpect(jsonPath("$.amountCredits").value(40));
        var cleared = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits, written_off_credits
                FROM qt_usages WHERE reservation_no = ?
                """, postpaidNo);
        assertEquals(0L, ((Number) cleared.get("unbilled_credits")).longValue());
        assertEquals(60L, ((Number) cleared.get("written_off_credits")).longValue());
        assertEquals(2L, count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'UNBILLED_ADJUSTMENT' AND target_id = ?
                """, user.id()));

        Refund refund = refundService.refund(user.id(), order.id(), null, "after write-off",
                "qc-guard-rk2-" + SEQ.incrementAndGet());
        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        ReconService.Report report = recon.run("quota-credit-it");
        assertEquals("OK", report.status(), report.diffJson());
        assertTrue(report.diffJson().contains("\"name\":\"unbilledWriteOffConsistency\",\"ok\":true"));
        assertTrue(report.diffJson().contains("\"name\":\"usagePriceConsistency\",\"ok\":true"));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void repayRequiresFullAvailableCreditsIsIdempotentAndConcurrencySafe() throws Exception {
        User user = accounts.register(uniqueUser(), "Password123", "repay");
        String userToken = loginToken(user.username());
        LocalDateTime now = LocalDateTime.now(clock);
        exposure.setLimit(0, user.id(), 200, "it");
        quota.settle(user.id(), postpaid("repay-job-1", 30_000, 15_000, now));

        String insufficient = mvc.perform(post("/api/quota/unbilled/repay")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(insufficient.contains("未结清"));
        assertTrue(insufficient.contains("60"));
        assertEquals(60L, count("""
                SELECT unbilled_credits FROM qt_usages WHERE reservation_no = 'postpaid:repay-job-1'
                """));

        assertTrue(wallet.issueOrderCredits(user.id(), LOT_SEQ.incrementAndGet(), 100, now));
        double repaidBefore = counterTotal("quota_unbilled_repaid_total");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<QuotaExposureService.RepayResult>> futures = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return exposure.repay(user.id());
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            long collected = 0;
            int winners = 0;
            for (Future<QuotaExposureService.RepayResult> future : futures) {
                QuotaExposureService.RepayResult result = future.get(20, TimeUnit.SECONDS);
                collected += result.collectedCredits();
                if (result.collectedCredits() > 0) {
                    winners++;
                }
            }
            assertEquals(60L, collected);
            assertEquals(1, winners);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(repaidBefore + 60, counterTotal("quota_unbilled_repaid_total"), 0.0001);
        assertEquals(40L, wallet.account(user.id()).availableCredits());
        var repaid = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits, written_off_credits
                FROM qt_usages WHERE reservation_no = 'postpaid:repay-job-1'
                """);
        assertEquals(60L, ((Number) repaid.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) repaid.get("unbilled_credits")).longValue());
        assertEquals(0L, ((Number) repaid.get("written_off_credits")).longValue());

        mvc.perform(post("/api/quota/unbilled/repay")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collectedCredits").value(0))
                .andExpect(jsonPath("$.availableCredits").value(40))
                .andExpect(jsonPath("$.unbilled.outstandingCredits").value(0));
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void fulfillmentAutoCollectsOldUnbilledUsingNewlyIssuedCredits() {
        User user = accounts.register(uniqueUser(), "Password123", "autocollect");
        LocalDateTime now = LocalDateTime.now(clock);
        exposure.setLimit(0, user.id(), 200, "it");
        quota.settle(user.id(), postpaid("auto-job-1", 30_000, 15_000, now));
        double collectedBefore = counterTotal("quota_unbilled_collected_total");

        Product small = products.create("qc-auto40-" + SEQ.incrementAndGet(), "小额包", 40, 40);
        Order smallOrder = orders.create(user.id(), small.id(), 1, "qc-auto40-order-" + SEQ.incrementAndGet());
        paymentService.pay(user.id(), smallOrder.id(), "qc-auto40-pay-" + SEQ.incrementAndGet());
        awaitFulfilled(smallOrder.id());
        var partial = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits FROM qt_usages
                WHERE reservation_no = 'postpaid:auto-job-1'
                """);
        assertEquals(40L, ((Number) partial.get("actual_credits")).longValue());
        assertEquals(20L, ((Number) partial.get("unbilled_credits")).longValue());
        assertEquals(0, wallet.account(user.id()).availableCredits());

        Product larger = products.create("qc-auto100-" + SEQ.incrementAndGet(), "大额包", 100, 100);
        Order largerOrder = orders.create(user.id(), larger.id(), 1, "qc-auto100-order-" + SEQ.incrementAndGet());
        paymentService.pay(user.id(), largerOrder.id(), "qc-auto100-pay-" + SEQ.incrementAndGet());
        awaitFulfilled(largerOrder.id());
        var cleared = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits, written_off_credits FROM qt_usages
                WHERE reservation_no = 'postpaid:auto-job-1'
                """);
        assertEquals(60L, ((Number) cleared.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) cleared.get("unbilled_credits")).longValue());
        assertEquals(0L, ((Number) cleared.get("written_off_credits")).longValue());
        assertEquals(80, wallet.account(user.id()).availableCredits());
        assertEquals(0L, count("""
                SELECT COALESCE(SUM(unbilled_credits), 0) FROM qt_usages
                WHERE user_id = ? AND reservation_no LIKE 'postpaid:%'
                """, user.id()));
        assertEquals(collectedBefore + 60, counterTotal("quota_unbilled_collected_total"), 0.0001);
        assertEquals(OrderStatus.FULFILLED, orders.get(smallOrder.id()).status());
        assertEquals(OrderStatus.FULFILLED, orders.get(largerOrder.id()).status());
        ReconService.Report report = recon.run("quota-credit-it");
        assertEquals("OK", report.status(), report.diffJson());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void reservationWriteOffMirrorsUsageAndAdminOverviewTracksOutstanding() throws Exception {
        String admin = tokenFor(uniqueUser(), "ADMIN");
        User user = accounts.register(uniqueUser(), "Password123", "reswriteoff");
        String userToken = loginToken(user.username());
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(user.id(), LOT_SEQ.incrementAndGet(), 3, now));
        Reservation reservation = quota.reserve(user.id(), "qc-reswo", "m-1", "chat", 2);
        var settled = quota.settle(user.id(), new QuotaService.UsageCommand(
                reservation.reservationNo(), "SUCCESS", 30_000, 15_000, 0, 0, 0, 1, 0, 0,
                "chat", now, null, null));
        assertEquals(3, settled.actualCredits());
        assertEquals(57, settled.unbilledCredits());

        exposure.refreshUnbilledMetrics();
        double usersBefore = gaugeValue("quota_unbilled_users");
        double creditsBefore = gaugeValue("quota_unbilled_outstanding_credits");
        assertTrue(usersBefore >= 1);
        assertTrue(creditsBefore >= 57);
        assertTrue(gaugeValue("quota_unbilled_oldest_age") >= 0);

        String overview = mvc.perform(get("/api/admin/quota/unbilled?limit=100")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Number> outstanding = JsonPath.read(overview,
                "$.users[?(@.userId == " + user.id() + ")].outstandingCredits");
        assertEquals(1, outstanding.size());
        assertEquals(57L, outstanding.get(0).longValue());
        mvc.perform(get("/api/admin/quota/unbilled/" + user.id())
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outstandingCredits").value(57))
                .andExpect(jsonPath("$.items[0].kind").value("RESERVATION"));
        mvc.perform(get("/api/quota/unbilled")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outstandingCredits").value(57));

        String batch = "qc-reswo-wo-" + SEQ.incrementAndGet();
        mvc.perform(post("/api/admin/quota/unbilled/adjustments")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"batchKey\":\"" + batch + "\",\"userId\":" + user.id()
                                + ",\"amountCredits\":57,\"reason\":\"reservation write-off\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(true));
        var reservationRow = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits, written_off_credits
                FROM qt_reservations WHERE reservation_no = ?
                """, reservation.reservationNo());
        var usageRow = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits, written_off_credits
                FROM qt_usages WHERE reservation_no = ?
                """, reservation.reservationNo());
        for (var row : List.of(reservationRow, usageRow)) {
            assertEquals(3L, ((Number) row.get("actual_credits")).longValue());
            assertEquals(0L, ((Number) row.get("unbilled_credits")).longValue());
            assertEquals(57L, ((Number) row.get("written_off_credits")).longValue());
        }
        exposure.refreshUnbilledMetrics();
        assertEquals(creditsBefore - 57, gaugeValue("quota_unbilled_outstanding_credits"), 0.001);
        assertTrue(gaugeValue("quota_unbilled_users") <= usersBefore);
        mvc.perform(get("/api/quota/unbilled")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outstandingCredits").value(0))
                .andExpect(jsonPath("$.items").isEmpty());

        ReconService.Report report = recon.run("quota-credit-it");
        assertEquals("OK", report.status(), report.diffJson());
        assertTrue(report.diffJson().contains("\"name\":\"usageDetailConsistency\",\"ok\":true"));
        assertTrue(report.diffJson().contains("\"name\":\"unbilledWriteOffConsistency\",\"ok\":true"));
    }

    private QuotaService.UsageCommand postpaid(String job, long promptTokens, long completionTokens,
                                               LocalDateTime now) {
        return new QuotaService.UsageCommand("postpaid:" + job, "SUCCESS", promptTokens,
                completionTokens, 0, 0, 0, 1, 0, 0, "chat", now, null, null);
    }

    private void insertUnbilledUsage(long userId, String reservationNo, long amount,
                                     LocalDateTime now) {
        jdbc.update("""
                INSERT INTO qt_usages
                    (reservation_no, user_id, outcome, job_type, reported_at, idempotency_key,
                     created_at, actual_credits, unbilled_credits)
                VALUES (?, ?, 'SUCCESS', 'chat', ?, ?, ?, 0, ?)
                """, reservationNo, userId, now, "usage:" + reservationNo, now, amount);
    }

    private void awaitFulfilled(long orderId) {
        for (int attempt = 0; attempt < 30; attempt++) {
            fulfillment.runOnce();
            if (orders.get(orderId).status() == OrderStatus.FULFILLED) {
                return;
            }
        }
        assertFalse(true, "order was not fulfilled: " + orderId);
    }

    private String tokenFor(String username, String role) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        if (role != null) {
            jdbc.update("UPDATE acct_users SET role = ? WHERE username = ?", role, username);
        }
        return loginToken(username);
    }

    private String loginToken(String username) throws Exception {
        String login = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(login))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private static String uniqueUser() {
        return "qcuser" + SEQ.incrementAndGet();
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        assertNotNull(value);
        return value;
    }

    private double counterTotal(String name) {
        return metrics.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double gaugeValue(String name) {
        Gauge gauge = metrics.find(name).gauge();
        assertNotNull(gauge, "gauge " + name);
        return gauge.value();
    }
}
