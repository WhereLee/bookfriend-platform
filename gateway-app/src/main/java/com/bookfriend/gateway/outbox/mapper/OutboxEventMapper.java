package com.bookfriend.gateway.outbox.mapper;

import com.bookfriend.gateway.outbox.model.OutboxEventRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code outbox_events}; rows are written in the business transaction. */
@Mapper
public interface OutboxEventMapper {

    int insert(
            @Param("eventType") String eventType,
            @Param("aggregateType") String aggregateType,
            @Param("aggregateId") String aggregateId,
            @Param("payloadJson") String payloadJson,
            @Param("nextAttemptAt") Instant nextAttemptAt,
            @Param("createdAt") Instant createdAt);

    List<OutboxEventRow> selectByAggregate(
            @Param("aggregateType") String aggregateType, @Param("aggregateId") String aggregateId);

    /** Locks due PENDING rows for the relay ({@code SKIP LOCKED} lets instances claim disjoint batches). */
    List<OutboxEventRow> selectDueForUpdate(@Param("now") Instant now, @Param("limit") int limit);

    /** Claims one due row (PENDING or expired SENDING lease) as SENDING for the given lease. */
    int markSending(@Param("id") long id, @Param("leaseUntil") Instant leaseUntil);

    int markPublished(@Param("id") long id, @Param("now") Instant now);

    int markRetry(
            @Param("id") long id,
            @Param("attempts") int attempts,
            @Param("nextAttemptAt") Instant nextAttemptAt,
            @Param("lastError") String lastError);

    int markFailed(@Param("id") long id, @Param("attempts") int attempts, @Param("lastError") String lastError);

    /** PAY-NEW-3: ops listing of outbox events (newest first, keyset by id). */
    List<OutboxEventRow> listByStatus(
            @Param("status") String status, @Param("beforeId") Long beforeId, @Param("limit") int limit);

    /** PAY-NEW-3: resets one FAILED event to PENDING so the relay retries it from scratch. */
    int resetToPending(@Param("id") long id, @Param("now") Instant now);

    /** Ops overview: number of events currently in the given status. */
    long countByStatus(@Param("status") String status);
}
