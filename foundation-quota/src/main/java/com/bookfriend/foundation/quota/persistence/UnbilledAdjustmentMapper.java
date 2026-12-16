package com.bookfriend.foundation.quota.persistence;

import com.bookfriend.foundation.quota.domain.UnbilledAdjustment;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UnbilledAdjustmentMapper {

    @Insert("""
            INSERT INTO wlt_unbilled_adjustments
                (batch_key, user_id, amount_credits, reason, operator_id, detail_json, created_at)
            VALUES (#{batchKey}, #{userId}, #{amountCredits}, #{reason}, #{operatorId},
                    #{detailJson}, #{createdAt})
            """)
    void insert(@Param("batchKey") String batchKey, @Param("userId") long userId,
                @Param("amountCredits") long amountCredits, @Param("reason") String reason,
                @Param("operatorId") long operatorId, @Param("detailJson") String detailJson,
                @Param("createdAt") LocalDateTime createdAt);

    @Select("""
            SELECT id, batch_key AS batchKey, user_id AS userId,
                   amount_credits AS amountCredits, reason, operator_id AS operatorId,
                   detail_json AS detailJson, created_at AS createdAt
            FROM wlt_unbilled_adjustments
            WHERE batch_key = #{batchKey}
            """)
    UnbilledAdjustment findByBatchKey(@Param("batchKey") String batchKey);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();
}
