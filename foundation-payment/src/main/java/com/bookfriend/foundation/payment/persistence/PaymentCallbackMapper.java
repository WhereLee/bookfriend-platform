package com.bookfriend.foundation.payment.persistence;

import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PaymentCallbackMapper {

    @Insert("""
            INSERT IGNORE INTO pay_callbacks
                (payment_no, external_txn_id, payload_sha256, signature, received_at, applied,
                 amount_cents, callback_status, reason)
            VALUES
                (#{paymentNo}, #{externalTxnId}, #{payloadSha256}, #{signature}, #{receivedAt},
                 #{applied}, #{amountCents}, #{callbackStatus}, #{reason})
            """)
    int insertIgnore(@Param("paymentNo") String paymentNo,
                     @Param("externalTxnId") String externalTxnId,
                     @Param("payloadSha256") String payloadSha256,
                     @Param("signature") String signature,
                     @Param("receivedAt") LocalDateTime receivedAt,
                     @Param("applied") boolean applied,
                     @Param("amountCents") long amountCents,
                     @Param("callbackStatus") String callbackStatus,
                     @Param("reason") String reason);

    @Select("""
            SELECT id, payment_no AS paymentNo, external_txn_id AS externalTxnId,
                   payload_sha256 AS payloadSha256, signature, received_at AS receivedAt,
                   applied, amount_cents AS amountCents, callback_status AS callbackStatus,
                   reason
            FROM pay_callbacks
            WHERE payment_no = #{paymentNo} AND external_txn_id = #{externalTxnId}
            FOR UPDATE
            """)
    PaymentCallbackRecord lockByPaymentAndExternal(@Param("paymentNo") String paymentNo,
                                                   @Param("externalTxnId") String externalTxnId);

    @Update("""
            UPDATE pay_callbacks
            SET applied = TRUE, updated_at = #{now}
            WHERE id = #{id} AND applied = FALSE
            """)
    int markApplied(@Param("id") long id, @Param("now") LocalDateTime now);

    @Select("""
            SELECT id, payment_no AS paymentNo, external_txn_id AS externalTxnId,
                   payload_sha256 AS payloadSha256, signature, received_at AS receivedAt,
                   applied, amount_cents AS amountCents, callback_status AS callbackStatus,
                   reason
            FROM pay_callbacks
            WHERE applied = FALSE AND received_at < #{cutoff}
              AND amount_cents IS NOT NULL AND callback_status IS NOT NULL
            ORDER BY id LIMIT #{limit}
            """)
    List<PaymentCallbackRecord> findUnappliedBefore(@Param("cutoff") LocalDateTime cutoff,
                                                    @Param("limit") int limit);
}
