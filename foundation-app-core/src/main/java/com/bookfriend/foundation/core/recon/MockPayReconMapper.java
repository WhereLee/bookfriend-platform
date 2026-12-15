package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MockPayReconMapper {

    @Select("""
            SELECT payment_no AS paymentNo, amount_cents AS amountCents, status,
                   external_txn_id AS externalTxnId, channel_payment_no AS channelPaymentNo,
                   channel_status AS channelStatus, created_at AS createdAt
            FROM pay_payments
            ORDER BY id
            """)
    List<MockPayReconCorePayment> listPayments();

    @Select("""
            SELECT refund_no AS refundNo, amount_cents AS amountCents, status,
                   channel_refund_no AS channelRefundNo, channel_status AS channelStatus,
                   created_at AS createdAt
            FROM pay_refunds
            ORDER BY id
            """)
    List<MockPayReconCoreRefund> listRefunds();

    @Select("""
            SELECT id, payment_no AS paymentNo, external_txn_id AS externalTxnId,
                   payload_sha256 AS payloadSha256, status, attempt_count AS attemptCount,
                   last_error AS lastError, verified, received_at AS receivedAt
            FROM pay_callbacks
            WHERE verified = TRUE AND received_at >= #{from}
            ORDER BY id
            """)
    List<MockPayReconCoreCallback> listVerifiedCallbacksSince(@Param("from") LocalDateTime from);

    @Select("""
            SELECT external_txn_id AS externalTxnId,
                   GROUP_CONCAT(DISTINCT payment_no ORDER BY payment_no SEPARATOR ',') AS paymentNos
            FROM pay_callbacks
            GROUP BY external_txn_id
            HAVING COUNT(DISTINCT payment_no) > 1
            ORDER BY external_txn_id
            """)
    List<MockPayReconCrossPayment> listCrossPaymentCallbacks();

    @Select("""
            SELECT CAST(UNIX_TIMESTAMP(installed_on) AS SIGNED)
            FROM flyway_schema_history
            WHERE version = '27' AND success = TRUE
            ORDER BY installed_rank
            LIMIT 1
            """)
    Long v27InstalledEpochSeconds();
}
