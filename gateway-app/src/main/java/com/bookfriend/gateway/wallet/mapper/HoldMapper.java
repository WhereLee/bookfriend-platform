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

    /** Claims expired holds for the sweeper; rows stay locked until the surrounding transaction ends. */
    List<HoldRow> selectExpiredForUpdate(@Param("now") Instant now, @Param("limit") int limit);

    /** Candidate overdue holds for the sweeper; locking/claiming happens per hold. */
    List<String> selectExpiredRequestIds(@Param("now") Instant now, @Param("limit") int limit);
}
