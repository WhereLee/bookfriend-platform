package com.bookfriend.foundation.catalog.persistence;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SessionOwnerMapper {

    @Insert("""
            INSERT INTO cat_session_owners (session_id, book_id, user_id, created_at)
            VALUES (#{sessionId}, #{bookId}, #{userId}, #{now})
            """)
    void insert(
            @Param("sessionId") String sessionId,
            @Param("bookId") long bookId,
            @Param("userId") long userId,
            @Param("now") LocalDateTime now);

    @Select("""
            SELECT session_id AS sessionId, book_id AS bookId, user_id AS userId, created_at AS createdAt
              FROM cat_session_owners WHERE session_id = #{sessionId}
            """)
    SessionOwner findBySession(String sessionId);

    @Delete("DELETE FROM cat_session_owners WHERE session_id = #{sessionId} AND user_id = #{userId}")
    int deleteOwned(@Param("sessionId") String sessionId, @Param("userId") long userId);
}
