package com.bookfriend.gateway.billing.mapper;

import com.bookfriend.gateway.billing.model.CreditGrantRow;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code credit_grants} (audit view of grants, idempotent by idempotency_key). */
@Mapper
public interface CreditGrantMapper {

    int insert(
            @Param("userId") long userId,
            @Param("source") String source,
            @Param("bucket") String bucket,
            @Param("amountMicros") long amountMicros,
            @Param("remainingMicros") long remainingMicros,
            @Param("periodStart") Instant periodStart,
            @Param("expiresAt") Instant expiresAt,
            @Param("idempotencyKey") String idempotencyKey,
            @Param("paymentOrderId") Long paymentOrderId,
            @Param("createdAt") Instant createdAt);

    Long selectIdByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey);

    CreditGrantRow selectByIdempotencyKeyForUpdate(@Param("idempotencyKey") String idempotencyKey);

    /** Marks a grant refunded and zeroes its remaining amount (guarded by refunded_at IS NULL). */
    int markRefunded(@Param("id") long id, @Param("refundNo") String refundNo, @Param("now") Instant now);
}
