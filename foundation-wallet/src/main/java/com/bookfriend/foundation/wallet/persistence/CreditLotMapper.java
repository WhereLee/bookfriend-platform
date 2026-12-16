package com.bookfriend.foundation.wallet.persistence;

import com.bookfriend.foundation.wallet.domain.CreditLot;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CreditLotMapper {

    String COLUMNS = """
            id, user_id AS userId, source_order_id AS sourceOrderId, granted_credits AS grantedCredits,
            consumed_credits AS consumedCredits, refunded_credits AS refundedCredits, status,
            created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO wlt_credit_lots
                (user_id, source_order_id, granted_credits, consumed_credits, refunded_credits,
                 status, created_at, updated_at)
            VALUES
                (#{userId}, #{orderId}, #{credits}, 0, 0, 'ACTIVE', #{now}, #{now})
            """)
    void insert(@Param("userId") long userId, @Param("orderId") long orderId,
                @Param("credits") long credits, @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + " FROM wlt_credit_lots WHERE source_order_id = #{orderId}")
    CreditLot findByOrderId(long orderId);

    @Select("SELECT " + COLUMNS + " FROM wlt_credit_lots WHERE source_order_id = #{orderId} FOR UPDATE")
    CreditLot lockByOrderId(long orderId);

    @Select("SELECT " + COLUMNS + " FROM wlt_credit_lots WHERE user_id = #{userId} ORDER BY id")
    List<CreditLot> listByUser(long userId);

    @Select("""
            SELECT id, user_id AS userId, source_order_id AS sourceOrderId, granted_credits AS grantedCredits,
                   consumed_credits AS consumedCredits, refunded_credits AS refundedCredits, status,
                   created_at AS createdAt
            FROM wlt_credit_lots
            WHERE user_id = #{userId} AND status = 'ACTIVE'
                  AND granted_credits - consumed_credits - refunded_credits > 0
            ORDER BY id
            FOR UPDATE
            """)
    List<CreditLot> listConsumable(long userId);

    @Update("""
            UPDATE wlt_credit_lots
            SET status = 'REFUNDED', updated_at = #{now}
            WHERE id = #{id} AND status = 'ACTIVE'
            """)
    int markRefunded(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_credit_lots
            SET consumed_credits = consumed_credits + #{amount},
                status = IF(granted_credits - consumed_credits - refunded_credits = 0,
                            'DEPLETED', status),
                updated_at = #{now}
            WHERE id = #{id} AND status = 'ACTIVE'
              AND granted_credits - consumed_credits - refunded_credits >= #{amount}
            """)
    int consume(@Param("id") long id, @Param("amount") long amount, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_credit_lots
            SET refunded_credits = refunded_credits + #{amount},
                status = IF(granted_credits - consumed_credits - refunded_credits = 0,
                            'REFUNDED', status),
                updated_at = #{now}
            WHERE id = #{id} AND status = 'ACTIVE'
              AND granted_credits - consumed_credits - refunded_credits >= #{amount}
            """)
    int addRefunded(@Param("id") long id, @Param("amount") long amount,
                    @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_credit_lots
            SET refunded_credits = refunded_credits - #{amount},
                status = IF(granted_credits - consumed_credits - refunded_credits > 0,
                            'ACTIVE', 'REFUNDED'),
                updated_at = #{now}
            WHERE id = #{id} AND refunded_credits >= #{amount}
              AND granted_credits >= consumed_credits + (refunded_credits - #{amount})
            """)
    int reduceRefunded(@Param("id") long id, @Param("amount") long amount,
                       @Param("now") LocalDateTime now);
}
