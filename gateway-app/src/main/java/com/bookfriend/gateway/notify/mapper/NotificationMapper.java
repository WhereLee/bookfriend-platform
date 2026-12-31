package com.bookfriend.gateway.notify.mapper;

import com.bookfriend.gateway.notify.model.NotificationRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code notifications}; inserts are deduplicated by {@code dedupe_key}. */
@Mapper
public interface NotificationMapper {

    int insertIgnore(
            @Param("userId") long userId,
            @Param("kind") String kind,
            @Param("title") String title,
            @Param("body") String body,
            @Param("dedupeKey") String dedupeKey,
            @Param("now") Instant now);

    List<NotificationRow> selectByUser(
            @Param("userId") long userId,
            @Param("beforeId") Long beforeId,
            @Param("unreadOnly") boolean unreadOnly,
            @Param("limit") int limit);

    int countUnread(@Param("userId") long userId);

    NotificationRow selectOwned(@Param("userId") long userId, @Param("id") long id);

    int markRead(@Param("userId") long userId, @Param("id") long id, @Param("now") Instant now);

    int markAllRead(@Param("userId") long userId, @Param("now") Instant now);
}
