package com.bookfriend.foundation.payment.refund;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RefundAttemptMapper {

    @Insert("""
            INSERT INTO pay_refund_attempts
                (refund_no, attempt_no, request_no, operation, result, error_message, duration_ms,
                 response_summary, created_at)
            VALUES
                (#{refundNo}, #{attemptNo}, #{requestNo}, #{operation}, #{result}, #{errorMessage},
                 #{durationMs}, #{responseSummary}, #{createdAt})
            """)
    void insert(@Param("refundNo") String refundNo, @Param("attemptNo") int attemptNo,
                @Param("requestNo") String requestNo, @Param("operation") String operation,
                @Param("result") String result, @Param("errorMessage") String errorMessage,
                @Param("durationMs") long durationMs,
                @Param("responseSummary") String responseSummary,
                @Param("createdAt") LocalDateTime createdAt);

    @Select("SELECT COALESCE(MAX(attempt_no), 0) FROM pay_refund_attempts WHERE refund_no = #{refundNo}")
    int maxAttemptNo(@Param("refundNo") String refundNo);

    @Select("""
            SELECT id, refund_no AS refundNo, attempt_no AS attemptNo, request_no AS requestNo,
                   operation, result, error_message AS errorMessage, duration_ms AS durationMs,
                   response_summary AS responseSummary, created_at AS createdAt
            FROM pay_refund_attempts
            WHERE refund_no = #{refundNo}
            ORDER BY attempt_no
            """)
    List<RefundAttempt> listByRefundNo(@Param("refundNo") String refundNo);
}
