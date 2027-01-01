package com.bookfriend.gateway.support.mapper;

import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** One durable helpfulness vote per (reader, article); repeated voting is idempotent. */
@Mapper
public interface KbVoteMapper {

    String selectKind(@Param("userId") long userId, @Param("articleId") long articleId);

    /** Inserts the first vote; returns 0 when a concurrent vote already exists. */
    int insertIgnore(
            @Param("userId") long userId,
            @Param("articleId") long articleId,
            @Param("kind") String kind,
            @Param("now") Instant now);

    /** Flips an existing vote to the other kind; returns 1 only when the kind actually changed. */
    int updateKind(
            @Param("userId") long userId,
            @Param("articleId") long articleId,
            @Param("kind") String kind,
            @Param("now") Instant now);
}
