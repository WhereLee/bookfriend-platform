package com.bookfriend.gateway.auth.mapper;

import com.bookfriend.gateway.auth.model.PasswordResetCodeRow;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for self-service password reset verification codes. */
@Mapper
public interface PasswordResetCodeMapper {

    int insert(PasswordResetCodeRow row);

    PasswordResetCodeRow selectLatestForUpdate(@Param("userId") long userId);

    int countRecentByUser(@Param("userId") long userId, @Param("since") Instant since);

    int incrementAttempts(@Param("id") long id);

    int consume(@Param("id") long id, @Param("now") Instant now);

    int deleteStale(@Param("before") Instant before);
}
