package com.bookfriend.gateway.wallet.mapper;

import com.bookfriend.gateway.wallet.model.HoldRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code holds}; state transitions are conditional on {@code status = 'HELD'}. */
@Mapper
public interface HoldMapper {

    int insert(HoldRow row);

    HoldRow selectByRequestId(@Param("requestId") String requestId);

    int markSettled(@Param("requestId") String requestId, @Param("now") Instant now);

    int markReleased(@Param("requestId") String requestId, @Param("now") Instant now);

    int markExpired(@Param("requestId") String requestId, @Param("now") Instant now);

    /**
     * MONEY-4: extends the expiry of a still-held request while a long stream keeps producing
     * output. Only ever moves {@code expires_at} forward, and only for the owning user's HELD row.
     */
    int extendExpiry(
            @Param("requestId") String requestId, @Param("userId") long userId, @Param("expiresAt") Instant expiresAt);

    /** Claims expired holds for the sweeper; rows stay locked until the surrounding transaction ends. */
    List<HoldRow> selectExpiredForUpdate(@Param("now") Instant now, @Param("limit") int limit);

    /** Candidate overdue holds for the sweeper; locking/claiming happens per hold. */
    List<String> selectExpiredRequestIds(@Param("now") Instant now, @Param("limit") int limit);
}
