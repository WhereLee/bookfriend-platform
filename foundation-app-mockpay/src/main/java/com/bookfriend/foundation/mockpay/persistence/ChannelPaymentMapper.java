package com.bookfriend.foundation.mockpay.persistence;

import com.bookfriend.foundation.mockpay.domain.ChannelPayment;
import com.bookfriend.foundation.mockpay.domain.ReconPaymentItem;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ChannelPaymentMapper {

    String COLUMNS = """
            id, channel_payment_no AS channelPaymentNo, merchant_payment_no AS merchantPaymentNo,
            amount_cents AS amountCents, subject, status, pay_url AS payUrl,
            expire_at AS expireAt, notify_url AS notifyUrl, external_txn_id AS externalTxnId,
            paid_at AS paidAt, fail_reason AS failReason, version,
            created_at AS createdAt, updated_at AS updatedAt
            """;

    @Insert("""
            INSERT INTO mp_payment_orders
                (channel_payment_no, merchant_payment_no, amount_cents, subject, status, pay_url,
                 expire_at, notify_url, version, created_at, updated_at)
            VALUES
                (#{channelPaymentNo}, #{merchantPaymentNo}, #{amountCents}, #{subject}, 'INITIATED',
                 #{payUrl}, #{expireAt}, #{notifyUrl}, 0, #{now}, #{now})
            """)
    int insert(@Param("channelPaymentNo") String channelPaymentNo,
               @Param("merchantPaymentNo") String merchantPaymentNo,
               @Param("amountCents") long amountCents,
               @Param("subject") String subject,
               @Param("payUrl") String payUrl,
               @Param("expireAt") LocalDateTime expireAt,
               @Param("notifyUrl") String notifyUrl,
               @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + " FROM mp_payment_orders WHERE channel_payment_no = #{channelPaymentNo}")
    ChannelPayment findByChannelPaymentNo(@Param("channelPaymentNo") String channelPaymentNo);

    @Select("SELECT " + COLUMNS
            + " FROM mp_payment_orders WHERE channel_payment_no = #{channelPaymentNo} FOR UPDATE")
    ChannelPayment lockByChannelPaymentNo(@Param("channelPaymentNo") String channelPaymentNo);

    @Select("SELECT " + COLUMNS
            + " FROM mp_payment_orders WHERE merchant_payment_no = #{merchantPaymentNo}")
    ChannelPayment findByMerchantPaymentNo(@Param("merchantPaymentNo") String merchantPaymentNo);

    @Update("""
            UPDATE mp_payment_orders
            SET status = 'PAID', external_txn_id = #{externalTxnId}, paid_at = #{now},
                fail_reason = NULL, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','FAILED','EXPIRED')
            """)
    int markPaid(@Param("id") long id, @Param("externalTxnId") String externalTxnId,
                 @Param("now") LocalDateTime now);

    @Update("""
            UPDATE mp_payment_orders
            SET status = 'FAILED', external_txn_id = #{externalTxnId}, fail_reason = #{reason},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'INITIATED'
            """)
    int markFailed(@Param("id") long id, @Param("externalTxnId") String externalTxnId,
                   @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Select("""
            SELECT id FROM mp_payment_orders
            WHERE status = 'INITIATED' AND expire_at <= #{now}
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<Long> findExpiredCandidateIds(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("""
            UPDATE mp_payment_orders
            SET status = 'EXPIRED', version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'INITIATED' AND expire_at <= #{now}
            """)
    int expireIfDue(@Param("id") long id, @Param("now") LocalDateTime now);

    @Select("<script>SELECT id, channel_payment_no AS channelPaymentNo,"
            + " merchant_payment_no AS merchantPaymentNo, amount_cents AS amountCents, status,"
            + " external_txn_id AS externalTxnId, paid_at AS paidAt, fail_reason AS failReason,"
            + " created_at AS createdAt, updated_at AS updatedAt"
            + " FROM mp_payment_orders WHERE id &gt; #{afterId}"
            + "<if test='from != null'> AND updated_at &gt;= #{from}</if>"
            + " ORDER BY id ASC LIMIT #{limit}</script>")
    List<ReconPaymentItem> reconPayments(@Param("from") LocalDateTime from,
                                         @Param("afterId") long afterId,
                                         @Param("limit") int limit);
}
