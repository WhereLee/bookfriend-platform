package com.bookfriend.foundation.common.outbox;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OutboxMapper {

    String COLUMNS = """
            id, aggregate_type AS aggregateType, aggregate_id AS aggregateId,
            event_type AS eventType, payload_json AS payloadJson, status, attempts,
            next_attempt_at AS nextAttemptAt, created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO common_outbox
                (aggregate_type, aggregate_id, event_type, payload_json, status, attempts, next_attempt_at, created_at)
            VALUES
                (#{aggregateType}, #{aggregateId}, #{eventType}, #{payloadJson}, 'NEW', 0, #{now}, #{now})
            """)
    void insert(
            @Param("aggregateType") String aggregateType,
            @Param("aggregateId") long aggregateId,
            @Param("eventType") String eventType,
            @Param("payloadJson") String payloadJson,
            @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
             FROM common_outbox
            WHERE status = 'NEW' AND next_attempt_at <= #{now}
            ORDER BY id
            LIMIT #{limit}
            """)
    List<OutboxEvent> findDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + """
             FROM common_outbox
            WHERE status = 'NEW' AND event_type = #{eventType} AND next_attempt_at <= #{now}
            ORDER BY id
            LIMIT #{limit}
            """)
    List<OutboxEvent> findDueByType(@Param("eventType") String eventType,
                                    @Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + """
             FROM common_outbox
            WHERE status = 'NEW' AND event_type = #{eventType}
              AND next_attempt_at <= #{now} AND created_at <= #{cutoff}
            ORDER BY id
            LIMIT #{limit}
            """)
    List<OutboxEvent> findDueByTypeBefore(@Param("eventType") String eventType,
                                          @Param("cutoff") LocalDateTime cutoff,
                                          @Param("now") LocalDateTime now,
                                          @Param("limit") int limit);

    @Update("""
            UPDATE common_outbox
            SET status = 'PUBLISHED', published_at = #{now}, last_error = NULL
            WHERE id = #{id} AND status = 'NEW'
            """)
    int markPublished(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE common_outbox
            SET attempts = attempts + 1, next_attempt_at = #{nextAt}, last_error = #{error}
            WHERE id = #{id} AND status = 'NEW'
            """)
    int markRetry(@Param("id") long id, @Param("nextAt") LocalDateTime nextAt,
                  @Param("error") String error);

    @Update("""
            UPDATE common_outbox
            SET status = 'DEAD', attempts = attempts + 1, last_error = #{error}
            WHERE id = #{id} AND status = 'NEW'
            """)
    int markDead(@Param("id") long id, @Param("error") String error);
}
