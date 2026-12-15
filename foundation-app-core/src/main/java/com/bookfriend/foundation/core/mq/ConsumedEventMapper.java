package com.bookfriend.foundation.core.mq;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ConsumedEventMapper {

    @Insert("""
            INSERT IGNORE INTO common_consumed_events
                (consumer_group, event_id, event_type, consumed_at)
            VALUES
                (#{consumerGroup}, #{eventId}, #{eventType}, #{now})
            """)
    int insertIgnore(@Param("consumerGroup") String consumerGroup,
                     @Param("eventId") long eventId,
                     @Param("eventType") String eventType,
                     @Param("now") LocalDateTime now);

    @Select("""
            SELECT COUNT(*) FROM common_consumed_events
            WHERE consumer_group = #{consumerGroup} AND event_id = #{eventId}
            """)
    int count(@Param("consumerGroup") String consumerGroup, @Param("eventId") long eventId);
}
