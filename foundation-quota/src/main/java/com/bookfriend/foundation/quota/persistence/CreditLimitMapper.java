package com.bookfriend.foundation.quota.persistence;

import com.bookfriend.foundation.quota.domain.CreditLimit;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface CreditLimitMapper {

    @Select("""
            SELECT user_id AS userId, credit_limit_credits AS creditLimitCredits,
                   updated_at AS updatedAt, updated_by AS updatedBy
            FROM qta_credit_limits
            WHERE user_id = #{userId}
            """)
    CreditLimit find(@Param("userId") long userId);

    @Insert("""
            INSERT INTO qta_credit_limits
                (user_id, credit_limit_credits, updated_at, updated_by)
            VALUES (#{userId}, #{creditLimitCredits}, #{now}, #{updatedBy})
            ON DUPLICATE KEY UPDATE
                credit_limit_credits = #{creditLimitCredits},
                updated_at = #{now},
                updated_by = #{updatedBy}
            """)
    void upsert(@Param("userId") long userId, @Param("creditLimitCredits") long creditLimitCredits,
                @Param("now") LocalDateTime now, @Param("updatedBy") Long updatedBy);

    @Select("""
            SELECT user_id AS userId, credit_limit_credits AS creditLimitCredits,
                   updated_at AS updatedAt, updated_by AS updatedBy
            FROM qta_credit_limits
            ORDER BY updated_at DESC, user_id
            LIMIT #{limit}
            """)
    List<CreditLimit> list(@Param("limit") int limit);
}
