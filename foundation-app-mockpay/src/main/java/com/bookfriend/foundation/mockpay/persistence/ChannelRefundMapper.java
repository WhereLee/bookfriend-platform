package com.bookfriend.foundation.mockpay.persistence;

import com.bookfriend.foundation.mockpay.domain.ChannelRefund;
import com.bookfriend.foundation.mockpay.domain.ReconRefundItem;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ChannelRefundMapper {

    String COLUMNS = """
            id, channel_refund_no AS channelRefundNo, merchant_refund_no AS merchantRefundNo,
            channel_payment_no AS channelPaymentNo, amount_cents AS amountCents, reason, status,
            fail_reason AS failReason, auto_complete_at AS autoCompleteAt,
            completed_at AS completedAt, version, created_at AS createdAt, updated_at AS updatedAt
            """;

    @Insert("""
            INSERT INTO mp_refund_orders
                (channel_refund_no, merchant_refund_no, channel_payment_no, amount_cents, reason,
                 status, auto_complete_at, version, created_at, updated_at)
            VALUES
                (#{channelRefundNo}, #{merchantRefundNo}, #{channelPaymentNo}, #{amountCents},
                 #{reason}, 'PROCESSING', #{autoCompleteAt}, 0, #{now}, #{now})
            """)
    int insert(@Param("channelRefundNo") String channelRefundNo,
               @Param("merchantRefundNo") String merchantRefundNo,
               @Param("channelPaymentNo") String channelPaymentNo,
               @Param("amountCents") long amountCents,
               @Param("reason") String reason,
               @Param("autoCompleteAt") LocalDateTime autoCompleteAt,
               @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + " FROM mp_refund_orders WHERE channel_refund_no = #{channelRefundNo}")
    ChannelRefund findByChannelRefundNo(@Param("channelRefundNo") String channelRefundNo);

    @Select("SELECT " + COLUMNS
            + " FROM mp_refund_orders WHERE channel_refund_no = #{channelRefundNo} FOR UPDATE")
    ChannelRefund lockByChannelRefundNo(@Param("channelRefundNo") String channelRefundNo);

    @Select("SELECT " + COLUMNS
            + " FROM mp_refund_orders WHERE merchant_refund_no = #{merchantRefundNo}")
    ChannelRefund findByMerchantRefundNo(@Param("merchantRefundNo") String merchantRefundNo);

    @Select("SELECT " + COLUMNS
            + " FROM mp_refund_orders WHERE merchant_refund_no = #{merchantRefundNo} FOR UPDATE")
    ChannelRefund lockByMerchantRefundNo(@Param("merchantRefundNo") String merchantRefundNo);

    @Select("SELECT " + COLUMNS
            + " FROM mp_refund_orders WHERE channel_payment_no = #{channelPaymentNo}"
            + " ORDER BY id ASC FOR UPDATE")
    List<ChannelRefund> lockByPayment(@Param("channelPaymentNo") String channelPaymentNo);

    @Update("""
            UPDATE mp_refund_orders
            SET status = #{status}, fail_reason = #{failReason}, completed_at = #{now},
                auto_complete_at = NULL, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING'
            """)
    int markTerminal(@Param("id") long id, @Param("status") String status,
                     @Param("failReason") String failReason, @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
             FROM mp_refund_orders
            WHERE status = 'PROCESSING' AND auto_complete_at IS NOT NULL AND auto_complete_at <= #{now}
            ORDER BY id ASC LIMIT #{limit}
            """)
    List<ChannelRefund> findDueAuto(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("<script>SELECT id, channel_refund_no AS channelRefundNo,"
            + " merchant_refund_no AS merchantRefundNo, channel_payment_no AS channelPaymentNo,"
            + " amount_cents AS amountCents, status, fail_reason AS failReason,"
            + " completed_at AS completedAt, created_at AS createdAt, updated_at AS updatedAt"
            + " FROM mp_refund_orders WHERE id &gt; #{afterId}"
            + "<if test='from != null'> AND updated_at &gt;= #{from}</if>"
            + " ORDER BY id ASC LIMIT #{limit}</script>")
    List<ReconRefundItem> reconRefunds(@Param("from") LocalDateTime from,
                                       @Param("afterId") long afterId,
                                       @Param("limit") int limit);
}
