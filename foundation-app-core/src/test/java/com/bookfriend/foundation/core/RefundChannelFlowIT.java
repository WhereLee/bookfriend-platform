package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.CreateRefundCommand;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import com.bookfriend.foundation.payment.refund.RefundChannelDispatcher;
import com.bookfriend.foundation.payment.refund.RefundChannelQueryWorker;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.RefundService;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RefundChannelFlowIT {

    private static final AtomicInteger SEQ = new AtomicInteger();

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-refund-uploads-");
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
        registry.add("bookfriend.payment.channel.mode", () -> "http");
        registry.add("bookfriend.payment.refund.dispatch-poll-ms", () -> "3600000");
        registry.add("bookfriend.payment.refund.query-poll-ms", () -> "3600000");
        registry.add("bookfriend.payment.refund.query-interval-ms", () -> "50");
        registry.add("bookfriend.payment.refund.query-max-backoff-ms", () -> "200");
        registry.add("bookfriend.payment.refund.wait-ms", () -> "0");
        registry.add("bookfriend.payment.refund.unknown-alert-after-minutes", () -> "10");
    }

    @MockitoBean
    private PaymentChannelClient channel;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private AccountService accounts;

    @Autowired
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private RefundService refundService;

    @Autowired
    private RefundChannelDispatcher dispatcher;

    @Autowired
    private RefundChannelQueryWorker queryWorker;

    @Autowired
    private RefundMapper refundMapper;

    @Autowired
    private PaymentMapper paymentMapper;

    @Autowired
    private WalletService wallet;

    @Autowired
    private QuotaService quota;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void immediateSuccessRefundWritesLedgerOrderAttemptsAndViews() throws Exception {
        Fixture f = fixture("imm", 1000L, 100, OrderStatus.FULFILLED, 0);
        AtomicReference<CreateRefundCommand> commandRef = new AtomicReference<>();
        doAnswer(invocation -> {
            CreateRefundCommand command = invocation.getArgument(0);
            commandRef.set(command);
            LocalDateTime now = LocalDateTime.now(clock);
            return new ChannelRefund("MREF-" + command.merchantRefundNo(),
                    command.merchantRefundNo(), command.channelPaymentNo(),
                    command.amountCents(), "SUCCEEDED", null, now, now, now);
        }).when(channel).createRefund(any());
        double succeededBefore = meterRegistry.counter("refund_state_total", "status",
                "SUCCEEDED").count();
        double createSuccessBefore = meterRegistry.counter("refund_channel_call_total",
                "operation", "create", "result", "SUCCESS").count();
        String key = unique("rk");

        Refund refund = refundService.refund(f.userId, f.orderId, null, "立即成功", key);

        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals(1000L, refund.amountCents());
        assertEquals("SUCCEEDED", refund.channelStatus());
        assertNotNull(refund.channelRefundNo());
        assertTrue(refund.channelRefundNo().startsWith("MREF-"));
        assertNotNull(refund.succeededAt());
        assertNotNull(refund.channelCompletedAt());
        assertNull(refund.nextQueryAt());
        assertNull(refund.leaseOwner());
        assertNull(refund.lastError());
        assertEquals(1, refund.attemptCount());
        CreateRefundCommand command = commandRef.get();
        assertNotNull(command);
        assertEquals(refund.refundNo(), command.merchantRefundNo());
        assertEquals(f.channelPaymentNo, command.channelPaymentNo());
        assertEquals(1000L, command.amountCents());
        assertEquals("立即成功", command.reason());

        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertNotNull(orderRefundedAt(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, lotRemaining(f.orderId));
        assertEquals("REFUNDED", lotStatus(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());

        List<Map<String, Object>> attempts = jdbc.queryForList("""
                SELECT attempt_no, operation, result, error_message, duration_ms,
                       response_summary, request_no
                FROM pay_refund_attempts WHERE refund_no = ? ORDER BY attempt_no
                """, refund.refundNo());
        assertEquals(1, attempts.size());
        Map<String, Object> attempt = attempts.get(0);
        assertEquals(1, ((Number) attempt.get("attempt_no")).intValue());
        assertEquals("CREATE", attempt.get("operation"));
        assertEquals("SUCCESS", attempt.get("result"));
        assertNull(attempt.get("error_message"));
        assertTrue(((Number) attempt.get("duration_ms")).longValue() >= 0L);
        assertTrue(((String) attempt.get("response_summary")).contains("status=SUCCEEDED"));
        assertNotNull(attempt.get("request_no"));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, refund.id()));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_type = 'order' AND target_id = ?
                """, f.orderId));
        String auditDetail = jdbc.queryForObject("""
                SELECT detail_json FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_type = 'order' AND target_id = ?
                """, String.class, f.orderId);
        assertNotNull(auditDetail);
        assertTrue(auditDetail.contains("\"amount_cents\":1000"));
        assertTrue(auditDetail.contains("\"claw_credits\":100"));
        assertEquals(succeededBefore + 1.0, meterRegistry.counter("refund_state_total", "status",
                "SUCCEEDED").count());
        assertEquals(createSuccessBefore + 1.0, meterRegistry.counter("refund_channel_call_total",
                "operation", "create", "result", "SUCCESS").count());

        Refund replay = refundService.refund(f.userId, f.orderId, null, "立即成功", key);
        assertEquals(refund.refundNo(), replay.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, replay.status());
        verify(channel, times(1)).createRefund(any());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, refund.id()));

        String token = login(f.username);
        mvc.perform(get("/api/refunds/" + refund.refundNo())
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelRefundNo").value(refund.channelRefundNo()))
                .andExpect(jsonPath("$.channelStatus").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelCompletedAt").isNotEmpty());
        mvc.perform(get("/api/orders/" + f.orderId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refunds[0].refundNo").value(refund.refundNo()))
                .andExpect(jsonPath("$.refunds[0].channelRefundNo")
                        .value(refund.channelRefundNo()))
                .andExpect(jsonPath("$.refunds[0].channelStatus").value("SUCCEEDED"));
    }

    @Test
    void refundInsideOuterTransactionCompletesSynchronously() {
        Fixture f = fixture("out", 1000L, 100, OrderStatus.FULFILLED, 0);
        stubCreateSucceeded();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        Refund refund = tx.execute(status -> {
            Refund result = refundService.refund(f.userId, f.orderId, null, "外部事务",
                    unique("rk"));
            assertNotNull(result);
            assertEquals(RefundStatus.SUCCEEDED, result.status());
            assertEquals("SUCCEEDED", result.channelStatus());
            assertEquals(1000L, paymentRefunded(f.orderId));
            assertEquals("REFUNDED", orderStatus(f.orderId));
            assertEquals(100L, lotRefunded(f.orderId));
            assertEquals(0L, wallet.account(f.userId).availableCredits());
            return result;
        });

        assertNotNull(refund);
        assertEquals(RefundStatus.SUCCEEDED, refundMapper.findByRefundNo(refund.refundNo()).status());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, refund.id()));
        verify(channel, times(1)).createRefund(any());
    }

    @Test
    void delayedProcessingThenQuerySuccessCompletesRefund() {
        Fixture f = fixture("delay", 1000L, 100, OrderStatus.FULFILLED, 0);
        stubCreateProcessing();
        stubQuerySucceeded();

        Refund refund = refundService.refund(f.userId, f.orderId, null, "延迟退款", unique("rk"));

        assertEquals(RefundStatus.PROCESSING, refund.status());
        assertNotNull(refund.channelRefundNo());
        assertEquals("PROCESSING", refund.channelStatus());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("FULFILLED", orderStatus(f.orderId));
        assertEquals(0L, lotRefunded(f.orderId));
        assertEquals(100L, wallet.account(f.userId).availableCredits());
        assertEquals(1, refund.attemptCount());

        awaitQueryFinished(refund.refundNo());

        Refund settled = refundMapper.findByRefundNo(refund.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        assertEquals("SUCCEEDED", settled.channelStatus());
        assertEquals(refund.channelRefundNo(), settled.channelRefundNo());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        List<Map<String, Object>> attempts = jdbc.queryForList("""
                SELECT attempt_no, operation, result FROM pay_refund_attempts
                WHERE refund_no = ? ORDER BY attempt_no
                """, refund.refundNo());
        assertEquals(2, attempts.size());
        assertEquals("CREATE", attempts.get(0).get("operation"));
        assertEquals("PROCESSING", attempts.get(0).get("result"));
        assertEquals("QUERY", attempts.get(1).get("operation"));
        assertEquals("SUCCESS", attempts.get(1).get("result"));
        verify(channel).queryRefund(settled.channelRefundNo());
    }

    @Test
    void explicitChannelFailureMarksFailedAndAllowsRetry() {
        Fixture f = fixture("fail", 1000L, 100, OrderStatus.FULFILLED, 0);
        doAnswer(invocation -> {
            CreateRefundCommand command = invocation.getArgument(0);
            LocalDateTime now = LocalDateTime.now(clock);
            return new ChannelRefund("MREF-" + command.merchantRefundNo(),
                    command.merchantRefundNo(), command.channelPaymentNo(),
                    command.amountCents(), "FAILED", "渠道余额不足", now, now, now);
        }).when(channel).createRefund(any());

        Refund failed = refundService.refund(f.userId, f.orderId, null, "渠道失败", unique("rk"));

        assertEquals(RefundStatus.FAILED, failed.status());
        assertEquals("渠道余额不足", failed.failedReason());
        assertEquals("FAILED", failed.channelStatus());
        assertNull(failed.succeededAt());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("FULFILLED", orderStatus(f.orderId));
        assertEquals(0L, lotRefunded(f.orderId));
        assertEquals(100L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        assertEquals(0L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, failed.id()));
        Map<String, Object> attempt = jdbc.queryForMap("""
                SELECT operation, result, error_message FROM pay_refund_attempts
                WHERE refund_no = ?
                """, failed.refundNo());
        assertEquals("CREATE", attempt.get("operation"));
        assertEquals("FAILED", attempt.get("result"));
        assertEquals("渠道余额不足", attempt.get("error_message"));

        stubCreateSucceeded();
        Refund retried = refundService.refund(f.userId, f.orderId, null, "失败后重试", unique("rk"));

        assertEquals(RefundStatus.SUCCEEDED, retried.status());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void channelRejectionMarksFailedWithoutTouchingLedger() {
        Fixture f = fixture("rej", 1000L, 100, OrderStatus.PAID, 0);
        doThrow(new PaymentChannelException(PaymentChannelException.Kind.REJECTED,
                "支付渠道拒绝请求 status=409", 409)).when(channel).createRefund(any());

        Refund failed = refundService.refund(f.userId, f.orderId, null, "渠道拒绝", unique("rk"));

        assertEquals(RefundStatus.FAILED, failed.status());
        assertEquals("REJECTED", failed.channelStatus());
        assertNotNull(failed.failedReason());
        assertTrue(failed.failedReason().contains("REJECTED"));
        assertNotNull(failed.lastError());
        assertTrue(failed.lastError().contains("REJECTED"));
        assertNull(failed.channelRefundNo());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("PAID", orderStatus(f.orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, failed.id()));
        Map<String, Object> attempt = jdbc.queryForMap("""
                SELECT operation, result, error_message FROM pay_refund_attempts
                WHERE refund_no = ?
                """, failed.refundNo());
        assertEquals("CREATE", attempt.get("operation"));
        assertEquals("REJECTED", attempt.get("result"));
        assertNotNull(attempt.get("error_message"));
        assertTrue(((String) attempt.get("error_message")).contains("REJECTED"));
        verify(channel, never()).queryRefund(anyString());
    }

    @Test
    void timeoutMarksUnknownThenLookupRecoveryAppliesSuccess() {
        Fixture f = fixture("unk", 1000L, 100, OrderStatus.PAID, 0);
        LocalDateTime created = LocalDateTime.now(clock);
        doThrow(new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                "支付渠道调用超时", 0)).when(channel).createRefund(any());
        doAnswer(invocation -> {
            String merchantRefundNo = invocation.getArgument(0);
            return new ChannelRefund("MREF-" + merchantRefundNo, merchantRefundNo,
                    f.channelPaymentNo, 1000L, "PROCESSING", null, null, created, created);
        }).when(channel).queryRefundByMerchantNo(anyString());
        doAnswer(invocation -> {
            String channelRefundNo = invocation.getArgument(0);
            LocalDateTime completedAt = LocalDateTime.now(clock);
            return new ChannelRefund(channelRefundNo, "", f.channelPaymentNo, 1000L, "SUCCEEDED",
                    null, completedAt, completedAt, completedAt);
        }).when(channel).queryRefund(anyString());

        Refund unknown = refundService.refund(f.userId, f.orderId, null, "超时未知", unique("rk"));

        assertEquals(RefundStatus.UNKNOWN, unknown.status());
        assertNull(unknown.channelRefundNo());
        assertNotNull(unknown.lastError());
        assertTrue(unknown.lastError().contains("TIMEOUT"));
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("PAID", orderStatus(f.orderId));
        assertEquals(1, unknown.attemptCount());

        awaitDispatchRecovered(unknown.refundNo(), RefundStatus.PROCESSING);
        Refund processing = refundMapper.findByRefundNo(unknown.refundNo());
        assertEquals(RefundStatus.PROCESSING, processing.status());
        assertEquals("MREF-" + unknown.refundNo(), processing.channelRefundNo());
        assertEquals("PROCESSING", processing.channelStatus());
        assertEquals(2, processing.attemptCount());
        assertEquals(0L, paymentRefunded(f.orderId));
        verify(channel).queryRefundByMerchantNo(unknown.refundNo());

        awaitQueryFinished(unknown.refundNo());
        Refund settled = refundMapper.findByRefundNo(unknown.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        List<Map<String, Object>> attempts = jdbc.queryForList("""
                SELECT attempt_no, operation, result FROM pay_refund_attempts
                WHERE refund_no = ? ORDER BY attempt_no
                """, unknown.refundNo());
        assertEquals(3, attempts.size());
        assertEquals("CREATE", attempts.get(0).get("operation"));
        assertEquals("TIMEOUT", attempts.get(0).get("result"));
        assertEquals("QUERY", attempts.get(1).get("operation"));
        assertEquals("PROCESSING", attempts.get(1).get("result"));
        assertEquals("QUERY", attempts.get(2).get("operation"));
        assertEquals("SUCCESS", attempts.get(2).get("result"));
        verify(channel).queryRefund("MREF-" + unknown.refundNo());
    }

    @Test
    void timeoutUnknownRetriesCreateWithSameMerchantRefundNo() {
        Fixture f = fixture("retry", 1000L, 100, OrderStatus.PAID, 0);
        doThrow(new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                "支付渠道调用超时", 0))
                .doAnswer(invocation -> {
                    CreateRefundCommand command = invocation.getArgument(0);
                    LocalDateTime now = LocalDateTime.now(clock);
                    return new ChannelRefund("MREF-" + command.merchantRefundNo(),
                            command.merchantRefundNo(), command.channelPaymentNo(),
                            command.amountCents(), "SUCCEEDED", null, now, now, now);
                }).when(channel).createRefund(any());

        Refund unknown = refundService.refund(f.userId, f.orderId, null, "超时重试", unique("rk"));
        assertEquals(RefundStatus.UNKNOWN, unknown.status());
        assertNull(unknown.channelRefundNo());

        awaitDispatchRecovered(unknown.refundNo(), RefundStatus.SUCCEEDED);

        Refund settled = refundMapper.findByRefundNo(unknown.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        ArgumentCaptor<CreateRefundCommand> commands =
                ArgumentCaptor.forClass(CreateRefundCommand.class);
        verify(channel, times(2)).createRefund(commands.capture());
        List<CreateRefundCommand> captured = commands.getAllValues();
        assertEquals(unknown.refundNo(), captured.get(0).merchantRefundNo());
        assertEquals(unknown.refundNo(), captured.get(1).merchantRefundNo());
        assertEquals(1000L, captured.get(0).amountCents());
        assertEquals(1000L, captured.get(1).amountCents());
        assertEquals(f.channelPaymentNo, captured.get(0).channelPaymentNo());
        assertEquals(f.channelPaymentNo, captured.get(1).channelPaymentNo());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        List<Map<String, Object>> attempts = jdbc.queryForList("""
                SELECT attempt_no, operation, result, error_message FROM pay_refund_attempts
                WHERE refund_no = ? ORDER BY attempt_no
                """, unknown.refundNo());
        assertEquals(3, attempts.size());
        assertEquals("CREATE", attempts.get(0).get("operation"));
        assertEquals("TIMEOUT", attempts.get(0).get("result"));
        assertEquals("QUERY", attempts.get(1).get("operation"));
        assertEquals("UNKNOWN", attempts.get(1).get("result"));
        assertEquals("CHANNEL_REFUND_NOT_FOUND", attempts.get(1).get("error_message"));
        assertEquals("CREATE", attempts.get(2).get("operation"));
        assertEquals("SUCCESS", attempts.get(2).get("result"));
        verify(channel).queryRefundByMerchantNo(unknown.refundNo());
    }

    @Test
    void unknownKeepsStatusAndExposesAgedAlertMetric() {
        Fixture f = fixture("age", 1000L, 100, OrderStatus.PAID, 0);
        doThrow(new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                "支付渠道调用超时", 0)).when(channel).createRefund(any());
        double unknownBefore = meterRegistry.counter("refund_unknown_total").count();

        Refund unknown = refundService.refund(f.userId, f.orderId, null, "长期未知", unique("rk"));

        assertEquals(RefundStatus.UNKNOWN, unknown.status());
        assertEquals(unknownBefore + 1.0, meterRegistry.counter("refund_unknown_total").count());
        assertEquals(0L, paymentRefunded(f.orderId));

        jdbc.update("UPDATE pay_refunds SET updated_at = ? WHERE refund_no = ?",
                LocalDateTime.now(clock).minusMinutes(20), unknown.refundNo());
        queryWorker.pollOnce();

        double aged = meterRegistry.get("bookfriend_refund_unknown_aged").gauge().value();
        assertTrue(aged >= 1.0, "aged gauge=" + aged);
        Refund stillUnknown = refundMapper.findByRefundNo(unknown.refundNo());
        assertEquals(RefundStatus.UNKNOWN, stillUnknown.status());
        assertNull(stillUnknown.succeededAt());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("PAID", orderStatus(f.orderId));
        assertEquals(0L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, unknown.id()));
        jdbc.update("""
                UPDATE pay_refunds SET status = 'FAILED', failed_reason = 'TEST_CLEANUP',
                    next_query_at = NULL WHERE refund_no = ?
                """, unknown.refundNo());
    }

    @Test
    void missingChannelPaymentNoDefersUntilPaymentSync() {
        Fixture f = fixture("nopay", 1000L, 100, OrderStatus.PAID, 0);
        jdbc.update("UPDATE pay_payments SET channel_payment_no = NULL WHERE id = ?",
                f.paymentId);
        LocalDateTime before = LocalDateTime.now(clock);

        Refund unknown = refundService.refund(f.userId, f.orderId, null, "缺渠道支付单号",
                unique("rk"));

        assertEquals(RefundStatus.UNKNOWN, unknown.status());
        assertEquals("CHANNEL_PAYMENT_NO_MISSING", unknown.lastError());
        assertNull(unknown.channelRefundNo());
        assertEquals(0, unknown.attemptCount());
        assertNotNull(unknown.nextQueryAt());
        assertFalse(unknown.nextQueryAt().isBefore(before.plusSeconds(4)));
        verify(channel, never()).createRefund(any());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("PAID", orderStatus(f.orderId));

        String channelPaymentNo = "MPAY-" + UUID.randomUUID();
        jdbc.update("""
                UPDATE pay_payments SET channel_payment_no = ?, channel_status = 'PAID'
                WHERE id = ?
                """, channelPaymentNo, f.paymentId);
        jdbc.update("UPDATE pay_refunds SET next_query_at = ? WHERE refund_no = ?",
                LocalDateTime.now(clock).minusSeconds(1), unknown.refundNo());
        stubCreateSucceeded();

        awaitDispatchRecovered(unknown.refundNo(), RefundStatus.SUCCEEDED);

        Refund settled = refundMapper.findByRefundNo(unknown.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        ArgumentCaptor<CreateRefundCommand> command =
                ArgumentCaptor.forClass(CreateRefundCommand.class);
        verify(channel).createRefund(command.capture());
        assertEquals(channelPaymentNo, command.getValue().channelPaymentNo());
        assertEquals(unknown.refundNo(), command.getValue().merchantRefundNo());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(0L, payLedger.imbalance());
    }

    @Test
    void duplicateApplyOnlyRecordsSuccessOnce() {
        Fixture f = fixture("dup", 1000L, 100, OrderStatus.FULFILLED, 0);
        stubCreateSucceeded();

        Refund refund = refundService.refund(f.userId, f.orderId, null, "重复补偿", unique("rk"));
        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?",
                "refund:" + refund.refundNo()));
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_token_txns WHERE idempotency_key = ?",
                "refundcredits:" + refund.refundNo()));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, refund.id()));
        long auditCount = count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_type = 'order' AND target_id = ?
                """, f.orderId);

        LocalDateTime now = LocalDateTime.now(clock);
        Refund second = refundService.applyRefundSuccess(refund.refundNo(),
                refund.channelRefundNo(), now, now);
        Refund third = refundService.applyRefundSuccess(refund.refundNo(),
                refund.channelRefundNo(), now, now);

        assertEquals(RefundStatus.SUCCEEDED, second.status());
        assertEquals(RefundStatus.SUCCEEDED, third.status());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?",
                "refund:" + refund.refundNo()));
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_token_txns WHERE idempotency_key = ?",
                "refundcredits:" + refund.refundNo()));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, refund.id()));
        assertEquals(auditCount, count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_type = 'order' AND target_id = ?
                """, f.orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void concurrentQueryAppliesSuccessOnlyOnce() throws Exception {
        Fixture f = fixture("concq", 1000L, 100, OrderStatus.FULFILLED, 0);
        stubCreateProcessing();
        stubQuerySucceeded();

        Refund refund = refundService.refund(f.userId, f.orderId, null, "并发查询", unique("rk"));
        assertEquals(RefundStatus.PROCESSING, refund.status());
        jdbc.update("UPDATE pay_refunds SET next_query_at = ? WHERE refund_no = ?",
                LocalDateTime.now(clock).minusSeconds(1), refund.refundNo());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return queryWorker.pollOnce();
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        int processed = 0;
        for (Future<Integer> future : futures) {
            processed += future.get(20, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals(1, processed);
        assertEquals(RefundStatus.SUCCEEDED, refundMapper.findByRefundNo(refund.refundNo()).status());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?",
                "refund:" + refund.refundNo()));
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_token_txns WHERE idempotency_key = ?",
                "refundcredits:" + refund.refundNo()));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, refund.id()));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_type = 'order' AND target_id = ?
                """, f.orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        verify(channel, times(1)).queryRefund(anyString());
    }

    @Test
    void concurrentRefundsCannotOverRefundInFlight() throws Exception {
        Fixture f = fixture("over", 1000L, 100, OrderStatus.FULFILLED, 0);
        stubCreateProcessing();
        stubQuerySucceeded();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Refund>> futures = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            String key = unique("rk");
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return refundService.refund(f.userId, f.orderId, 600L, "并发退款", key);
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        Refund winner = null;
        int rejected = 0;
        for (Future<Refund> future : futures) {
            try {
                Refund result = future.get(20, TimeUnit.SECONDS);
                assertTrue(winner == null, "同一支付单并发 600 只能成功一笔");
                winner = result;
            } catch (ExecutionException failure) {
                assertTrue(failure.getCause() instanceof
                                PaymentExceptions.RefundNotAllowedException,
                        String.valueOf(failure.getCause()));
                rejected++;
            }
        }
        pool.shutdownNow();

        assertNotNull(winner);
        assertEquals(1, rejected);
        assertEquals(RefundStatus.PROCESSING, winner.status());
        assertEquals(600L, winner.amountCents());
        assertEquals(1L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", f.orderId));
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals(0L, lotRefunded(f.orderId));

        awaitQueryFinished(winner.refundNo());
        Refund settled = refundMapper.findByRefundNo(winner.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        assertEquals(600L, paymentRefunded(f.orderId));
        assertEquals("FULFILLED", orderStatus(f.orderId));
        assertEquals(60L, lotRefunded(f.orderId));
        assertEquals(40L, lotRemaining(f.orderId));
        assertEquals(40L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void latePaymentCompensationCompletesAsynchronouslyWithoutMarkingOrderRefunded() {
        Fixture f = fixture("late", 1000L, 100, OrderStatus.CLOSED, 0);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        Refund created = tx.execute(status -> {
            LocalDateTime now = LocalDateTime.now(clock);
            wallet.postPaymentSuccess(f.userId, f.paymentNo, f.orderId, f.amountCents,
                    "pay:" + f.paymentNo, now);
            return refundService.requestLateRefund(orders.get(f.orderId),
                    paymentMapper.findById(f.paymentId), now);
        });

        assertNotNull(created);
        assertEquals(RefundStatus.REQUESTED, created.status());
        assertEquals("LATE_PAYMENT_AUTO_REFUND", created.reason());
        assertEquals(1000L, created.amountCents());
        assertEquals("late-refund:" + f.paymentNo, created.idempotencyKey());
        assertNotNull(created.nextQueryAt());
        assertNull(created.channelRefundNo());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("CLOSED", orderStatus(f.orderId));

        Refund replay = tx.execute(status -> refundService.requestLateRefund(orders.get(f.orderId),
                paymentMapper.findById(f.paymentId), LocalDateTime.now(clock)));
        assertNotNull(replay);
        assertEquals(created.refundNo(), replay.refundNo());
        assertEquals(1L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", f.orderId));

        stubCreateProcessing();
        stubQuerySucceeded();
        assertEquals(1, dispatcher.dispatchOnce());
        Refund processing = refundMapper.findByRefundNo(created.refundNo());
        assertEquals(RefundStatus.PROCESSING, processing.status());
        assertEquals(0L, paymentRefunded(f.orderId));
        assertEquals("CLOSED", orderStatus(f.orderId));

        awaitQueryFinished(created.refundNo());
        Refund settled = refundMapper.findByRefundNo(created.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        assertEquals("SUCCEEDED", settled.channelStatus());
        assertEquals(1000L, paymentRefunded(f.orderId));
        assertEquals("CLOSED", orderStatus(f.orderId));
        assertNull(orderRefundedAt(f.orderId));
        assertTrue(wallet.lots(f.userId).isEmpty());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, settled.id()));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_type = 'order' AND target_id = ?
                """, f.orderId));
        verify(channel, times(1)).createRefund(any());
    }

    @Test
    void latePaymentOnAlreadyPaidOrderDoesNotRefundOrderOrClawCredits() {
        Fixture f = fixture("latepaid", 1000L, 100, OrderStatus.FULFILLED, 0);
        SecondPayment late = addSecondSucceededPayment(f);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        Refund created = tx.execute(status -> {
            LocalDateTime now = LocalDateTime.now(clock);
            wallet.postPaymentSuccess(f.userId, late.paymentNo, f.orderId, f.amountCents,
                    "pay:" + late.paymentNo, now);
            return refundService.requestLateRefund(orders.get(f.orderId),
                    paymentMapper.findById(late.paymentId), now);
        });
        assertNotNull(created);
        assertEquals(RefundStatus.REQUESTED, created.status());
        assertEquals("LATE_PAYMENT_AUTO_REFUND", created.reason());

        stubCreateProcessing();
        stubQuerySucceeded();
        assertEquals(1, dispatcher.dispatchOnce());
        awaitQueryFinished(created.refundNo());

        Refund settled = refundMapper.findByRefundNo(created.refundNo());
        assertEquals(RefundStatus.SUCCEEDED, settled.status());
        assertEquals(1000L, paymentRefundedByPaymentId(late.paymentId));
        assertEquals(0L, paymentRefundedByPaymentId(f.paymentId));
        assertEquals("FULFILLED", orderStatus(f.orderId));
        assertNull(orderRefundedAt(f.orderId));
        assertEquals(0L, lotRefunded(f.orderId));
        assertEquals(100L, lotRemaining(f.orderId));
        assertEquals(100L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'refund.succeeded' AND aggregate_id = ?
                """, settled.id()));

        stubCreateSucceeded();
        Refund primaryRefund = refundService.refund(f.userId, f.orderId, null, "主支付退款",
                unique("rk"));
        assertEquals(RefundStatus.SUCCEEDED, primaryRefund.status());
        assertEquals(1000L, paymentRefundedByPaymentId(f.paymentId));
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, lotRemaining(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void refundGuardRejectsOpenReservationUntilReleased() {
        Fixture f = fixture("guard", 1000L, 100, OrderStatus.FULFILLED, 0);
        Reservation reservation = quota.reserve(f.userId, unique("sess"), unique("msg"), "chat",
                50L);
        assertEquals(50L, reservation.reservedCredits());

        PaymentExceptions.RefundNotAllowedException blocked = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(f.userId, f.orderId, null, "守卫拦截", unique("rk")));

        assertTrue(blocked.getMessage().contains("额度预留"));
        assertEquals(0L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", f.orderId));
        assertEquals(0L, paymentRefunded(f.orderId));
        verify(channel, never()).createRefund(any());

        quota.settle(f.userId, new QuotaService.UsageCommand(reservation.reservationNo(),
                "CANCELLED", 0, 0, 0, 0, 0, 1, 0, 0, "chat", LocalDateTime.now(clock), null, null));
        stubCreateSucceeded();

        Refund refund = refundService.refund(f.userId, f.orderId, null, "释放后退款", unique("rk"));

        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void refundGuardReleasesAfterFinalizeUnusedZeroUsage() {
        Fixture f = fixture("finguard", 1000L, 100, OrderStatus.FULFILLED, 0);
        Reservation reservation = quota.reserve(f.userId, unique("sess"), unique("msg"), "chat",
                50L);
        assertEquals(50L, reservation.reservedCredits());

        PaymentExceptions.RefundNotAllowedException blocked = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(f.userId, f.orderId, null, "守卫拦截", unique("rk")));
        assertTrue(blocked.getMessage().contains("额度预留"));
        assertEquals(0L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", f.orderId));
        assertEquals(0L, paymentRefunded(f.orderId));
        verify(channel, never()).createRefund(any());

        QuotaService.FinalizeUnusedResult finalized = quota.finalizeUnused(
                new QuotaService.FinalizeUnusedCommand(reservation.reservationNo(), "PYTHON",
                        unique("finalize"), "cancelled_without_usage"));
        assertEquals("RELEASED", finalized.status());
        assertEquals("CANCELLED", finalized.outcome());
        assertEquals(0L, finalized.actualCredits());
        assertFalse(finalized.charged());
        assertFalse(finalized.idempotent());
        assertFalse(quota.hasOpenReservations(f.userId));
        assertEquals(100L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, wallet.account(f.userId).frozenCredits());
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM qt_usages
                WHERE reservation_no = ? AND outcome = 'CANCELLED' AND actual_credits = 0
                  AND unbilled_credits = 0 AND source = 'PYTHON'
                """, reservation.reservationNo()));

        stubCreateSucceeded();
        Refund refund = refundService.refund(f.userId, f.orderId, null, "零用量收口后退款",
                unique("rk"));

        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals("REFUNDED", orderStatus(f.orderId));
        assertEquals(100L, lotRefunded(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void refundGuardRejectsClosedOrderAndExpiredWindow() {
        Fixture closed = fixture("guardc", 1000L, 100, OrderStatus.CLOSED, 0);
        PaymentExceptions.RefundNotAllowedException closedError = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(closed.userId, closed.orderId, null, "关单",
                        unique("rk")));
        assertEquals("订单状态不允许退款", closedError.getMessage());
        assertEquals(0L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?",
                closed.orderId));

        Fixture expired = fixture("guardw", 1000L, 100, OrderStatus.PAID, 0);
        jdbc.update("UPDATE ord_orders SET paid_at = ? WHERE id = ?",
                LocalDateTime.now(clock).minusHours(200), expired.orderId);
        PaymentExceptions.RefundNotAllowedException windowError = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(expired.userId, expired.orderId, null, "过期",
                        unique("rk")));
        assertEquals("已超过退款窗口", windowError.getMessage());
        assertEquals(0L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?",
                expired.orderId));
        verify(channel, never()).createRefund(any());
    }

    @Test
    void fulfilledRefundBoundsByUnconsumedCredits() {
        Fixture f = fixture("bound", 1000L, 3, OrderStatus.FULFILLED, 1);

        PaymentExceptions.RefundNotAllowedException over = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(f.userId, f.orderId, 700L, "超额", unique("rk")));
        assertEquals("超过可退上限", over.getMessage());
        assertEquals(0L, count("SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", f.orderId));

        stubCreateSucceeded();
        Refund refund = refundService.refund(f.userId, f.orderId, null, "部分退款", unique("rk"));

        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals(666L, refund.amountCents());
        assertEquals(666L, paymentRefunded(f.orderId));
        assertEquals("FULFILLED", orderStatus(f.orderId));
        assertEquals(2L, lotRefunded(f.orderId));
        assertEquals(0L, lotRemaining(f.orderId));
        assertEquals("REFUNDED", lotStatus(f.orderId));
        assertEquals(0L, wallet.account(f.userId).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    private void stubCreateSucceeded() {
        doAnswer(invocation -> {
            CreateRefundCommand command = invocation.getArgument(0);
            LocalDateTime now = LocalDateTime.now(clock);
            return new ChannelRefund("MREF-" + command.merchantRefundNo(),
                    command.merchantRefundNo(), command.channelPaymentNo(),
                    command.amountCents(), "SUCCEEDED", null, now, now, now);
        }).when(channel).createRefund(any());
    }

    private void stubCreateProcessing() {
        doAnswer(invocation -> {
            CreateRefundCommand command = invocation.getArgument(0);
            LocalDateTime now = LocalDateTime.now(clock);
            return new ChannelRefund("MREF-" + command.merchantRefundNo(),
                    command.merchantRefundNo(), command.channelPaymentNo(),
                    command.amountCents(), "PROCESSING", null, null, now, now);
        }).when(channel).createRefund(any());
    }

    private void stubQuerySucceeded() {
        doAnswer(invocation -> {
            String channelRefundNo = invocation.getArgument(0);
            LocalDateTime now = LocalDateTime.now(clock);
            return new ChannelRefund(channelRefundNo, "", "", 0L, "SUCCEEDED", null, now, now,
                    now);
        }).when(channel).queryRefund(anyString());
    }

    private void awaitQueryFinished(String refundNo) {
        await("退款查询收口 " + refundNo, () -> {
            queryWorker.pollOnce();
            Refund current = refundMapper.findByRefundNo(refundNo);
            return current != null && current.status() == RefundStatus.SUCCEEDED;
        });
    }

    private void awaitDispatchRecovered(String refundNo, RefundStatus expected) {
        await("退款派发恢复 " + refundNo + " -> " + expected, () -> {
            dispatcher.dispatchOnce();
            Refund current = refundMapper.findByRefundNo(refundNo);
            return current != null && current.status() == expected;
        });
    }

    private void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断", interrupted);
            }
        }
        if (!condition.getAsBoolean()) {
            throw new AssertionError("等待超时: " + description);
        }
    }

    private Fixture fixture(String label, long priceCents, int credits, OrderStatus status,
                            int consumedCredits) {
        TestUser user = registerUser(label);
        Product product = products.create(unique("sku_" + label), "退款渠道测试包", credits,
                priceCents);
        Order order = orders.create(user.id(), product.id(), 1, unique("ord"));
        LocalDateTime now = LocalDateTime.now(clock);
        switch (status) {
            case PAID -> jdbc.update("""
                    UPDATE ord_orders SET status = 'PAID', paid_at = ?, version = version + 1,
                        updated_at = ? WHERE id = ?
                    """, now, now, order.id());
            case FULFILLED -> jdbc.update("""
                    UPDATE ord_orders SET status = 'FULFILLED', paid_at = ?, fulfilled_at = ?,
                        version = version + 1, updated_at = ? WHERE id = ?
                    """, now.minusMinutes(1), now.minusSeconds(30), now, order.id());
            case CLOSED -> jdbc.update("""
                    UPDATE ord_orders SET status = 'CLOSED', closed_at = ?, version = version + 1,
                        updated_at = ? WHERE id = ?
                    """, now.minusSeconds(30), now, order.id());
            default -> {
            }
        }
        String paymentNo = "PAY-" + UUID.randomUUID();
        String channelPaymentNo = "MPAY-" + UUID.randomUUID();
        long paymentId = insertSucceededPayment(order.id(), user.id(), priceCents, paymentNo,
                channelPaymentNo, now);
        if (status == OrderStatus.FULFILLED) {
            assertTrue(wallet.issueOrderCredits(user.id(), order.id(), credits, now));
            if (consumedCredits > 0) {
                assertTrue(wallet.postpaidCharge(user.id(), unique("consume"), consumedCredits,
                        now));
            }
        }
        return new Fixture(user.id(), user.username(), order.id(), paymentId, paymentNo,
                channelPaymentNo, priceCents, credits);
    }

    private long insertSucceededPayment(long orderId, long userId, long amountCents,
                                        String paymentNo, String channelPaymentNo,
                                        LocalDateTime now) {
        jdbc.update("""
                INSERT INTO pay_payments
                    (payment_no, order_id, user_id, amount_cents, channel, status,
                     external_txn_id, idempotency_key, request_hash, succeeded_at, version,
                     created_at, updated_at, channel_payment_no, channel_status,
                     last_channel_sync_at)
                VALUES (?, ?, ?, ?, 'MOCK', 'SUCCEEDED', ?, ?, NULL, ?, 0, ?, ?, ?, 'PAID', ?)
                """, paymentNo, orderId, userId, amountCents, "MPTXN-" + UUID.randomUUID(),
                "pay-" + UUID.randomUUID(), now, now, now, channelPaymentNo, now);
        Long id = jdbc.queryForObject("SELECT id FROM pay_payments WHERE payment_no = ?",
                Long.class, paymentNo);
        assertNotNull(id);
        return id;
    }

    private SecondPayment addSecondSucceededPayment(Fixture f) {
        LocalDateTime now = LocalDateTime.now(clock);
        String paymentNo = "PAY-" + UUID.randomUUID();
        String channelPaymentNo = "MPAY-" + UUID.randomUUID();
        long paymentId = insertSucceededPayment(f.orderId, f.userId, f.amountCents, paymentNo,
                channelPaymentNo, now);
        return new SecondPayment(paymentId, paymentNo, channelPaymentNo);
    }

    private TestUser registerUser(String label) {
        String username = unique("rf" + label);
        User user = accounts.register(username, "Password123", label);
        return new TestUser(user.id(), username);
    }

    private String login(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private long paymentRefunded(long orderId) {
        Long value = jdbc.queryForObject("""
                SELECT refunded_cents FROM pay_payments
                WHERE order_id = ? AND status = 'SUCCEEDED' ORDER BY id LIMIT 1
                """, Long.class, orderId);
        return value == null ? 0L : value;
    }

    private long paymentRefundedByPaymentId(long paymentId) {
        Long value = jdbc.queryForObject("SELECT refunded_cents FROM pay_payments WHERE id = ?",
                Long.class, paymentId);
        return value == null ? 0L : value;
    }

    private String orderStatus(long orderId) {
        return jdbc.queryForObject("SELECT status FROM ord_orders WHERE id = ?", String.class,
                orderId);
    }

    private LocalDateTime orderRefundedAt(long orderId) {
        return jdbc.query("SELECT refunded_at FROM ord_orders WHERE id = ?",
                resultSet -> resultSet.next() ? resultSet.getObject(1, LocalDateTime.class) : null,
                orderId);
    }

    private long lotRefunded(long orderId) {
        return count("""
                SELECT COALESCE(refunded_credits, 0) FROM wlt_credit_lots
                WHERE source_order_id = ?
                """, orderId);
    }

    private long lotRemaining(long orderId) {
        return count("""
                SELECT granted_credits - consumed_credits - refunded_credits FROM wlt_credit_lots
                WHERE source_order_id = ?
                """, orderId);
    }

    private String lotStatus(long orderId) {
        return jdbc.queryForObject("SELECT status FROM wlt_credit_lots WHERE source_order_id = ?",
                String.class, orderId);
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    private static String unique(String prefix) {
        return prefix + SEQ.incrementAndGet() + "_"
                + UUID.randomUUID().toString().substring(0, 6);
    }

    private record TestUser(long id, String username) {
    }

    private record Fixture(long userId, String username, long orderId, long paymentId,
                           String paymentNo, String channelPaymentNo, long amountCents,
                           int credits) {
    }

    private record SecondPayment(long paymentId, String paymentNo, String channelPaymentNo) {
    }
}
