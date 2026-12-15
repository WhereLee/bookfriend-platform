package com.bookfriend.foundation.core.payment;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

public final class PaymentTestSupport {

    public static final String CALLBACK_SECRET = "test-payment-callback-secret-0123456789";
    public static final String CHANNEL_SECRET = "test-payment-channel-secret-0123456789";
    public static final String CALLBACK_TARGET = PaymentChannelProtocol.CALLBACK_PATH;
    public static final Duration WAIT = Duration.ofSeconds(10);

    private PaymentTestSupport() {
    }

    public static String newNonce() {
        return "nonce-" + UUID.randomUUID().toString().replace("-", "");
    }

    public static ResultActions callback(MockMvc mvc, String body, String nonce, String secret)
            throws Exception {
        return callback(mvc, body, nonce, secret, Instant.now().getEpochSecond());
    }

    public static ResultActions callback(MockMvc mvc, String body, String nonce, String secret,
                                         long timestamp) throws Exception {
        String signature = HmacSigner.sign(secret, "POST", CALLBACK_TARGET,
                Long.toString(timestamp), nonce, body.getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post(CALLBACK_TARGET)
                .header(PaymentChannelProtocol.TS_HEADER, Long.toString(timestamp))
                .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                .header(PaymentChannelProtocol.SIG_HEADER, signature)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    public static ResultActions callbackWithoutHeaders(MockMvc mvc, String body) throws Exception {
        return mvc.perform(post(CALLBACK_TARGET)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    public static String callbackBody(String paymentNo, String externalTxnId, long amountCents,
                                      String status, String reason) {
        return "{\"paymentNo\":\"" + paymentNo + "\",\"externalTxnId\":\"" + externalTxnId
                + "\",\"amountCents\":" + amountCents + ",\"status\":\"" + status
                + "\",\"reason\":" + (reason == null ? "null" : "\"" + reason + "\"") + "}";
    }

    public static void await(String description, BooleanSupplier condition) {
        await(description, WAIT, condition);
    }

    public static void await(String description, Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(25L);
        }
        if (condition.getAsBoolean()) {
            return;
        }
        throw new AssertionError("等待超时: " + description);
    }

    public static void awaitInbox(String description, PaymentCallbackInboxWorker worker,
                                  BooleanSupplier condition) {
        await(description, () -> {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                worker.pollOnce();
            } catch (RuntimeException ignored) {
            }
            return condition.getAsBoolean();
        });
    }

    public static void awaitPaymentStatus(JdbcTemplate jdbc, String paymentNo,
                                          String expectedStatus) {
        awaitPaymentStatus(jdbc, paymentNo, expectedStatus, WAIT);
    }

    public static void awaitPaymentStatus(JdbcTemplate jdbc, String paymentNo,
                                          String expectedStatus, Duration timeout) {
        await("payment " + paymentNo + " -> " + expectedStatus, timeout,
                () -> expectedStatus.equals(paymentStatus(jdbc, paymentNo)));
    }

    public static String paymentStatus(JdbcTemplate jdbc, String paymentNo) {
        return jdbc.query("SELECT status FROM pay_payments WHERE payment_no = ?",
                resultSet -> resultSet.next() ? resultSet.getString(1) : null, paymentNo);
    }

    public static void awaitRefundStatus(JdbcTemplate jdbc, String refundNo,
                                         String expectedStatus) {
        awaitRefundStatus(jdbc, refundNo, expectedStatus, WAIT);
    }

    public static void awaitRefundStatus(JdbcTemplate jdbc, String refundNo,
                                         String expectedStatus, Duration timeout) {
        await("refund " + refundNo + " -> " + expectedStatus, timeout,
                () -> expectedStatus.equals(refundStatus(jdbc, refundNo)));
    }

    public static String refundStatus(JdbcTemplate jdbc, String refundNo) {
        return jdbc.query("SELECT status FROM pay_refunds WHERE refund_no = ?",
                resultSet -> resultSet.next() ? resultSet.getString(1) : null, refundNo);
    }

    public static void awaitInboxStatus(JdbcTemplate jdbc, String paymentNo, String externalTxnId,
                                        String expectedStatus, Duration timeout) {
        await("callback inbox (" + paymentNo + "," + externalTxnId + ") -> " + expectedStatus,
                timeout, () -> expectedStatus.equals(inboxStatus(jdbc, paymentNo, externalTxnId)));
    }

    public static String inboxStatus(JdbcTemplate jdbc, String paymentNo, String externalTxnId) {
        return jdbc.query("""
                SELECT status FROM pay_callbacks
                WHERE payment_no = ? AND external_txn_id = ?
                """, resultSet -> resultSet.next() ? resultSet.getString(1) : null,
                paymentNo, externalTxnId);
    }

    public static long scalar(JdbcTemplate jdbc, String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("等待被中断", interrupted);
        }
    }
}
