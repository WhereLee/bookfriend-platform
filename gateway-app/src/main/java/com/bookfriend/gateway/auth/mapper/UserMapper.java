package com.bookfriend.gateway.auth.mapper;

import com.bookfriend.gateway.auth.model.UserRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code users}. SQL lives in {@code mapper/auth/UserMapper.xml}. */
@Mapper
public interface UserMapper {

    int insert(UserRow user);

    UserRow selectById(@Param("id") long id);

    UserRow selectByEmail(@Param("email") String email);

    long count();

    int updateStatus(@Param("id") long id, @Param("status") String status, @Param("now") java.time.Instant now);

    int updatePassword(
            @Param("id") long id, @Param("passwordHash") String passwordHash, @Param("now") java.time.Instant now);

    /** OPS-6 / AUTH-NEW-3: stores a one-time temporary password that must be changed before use. */
    int updateTemporaryPassword(
            @Param("id") long id,
            @Param("passwordHash") String passwordHash,
            @Param("pwdExpiresAt") java.time.Instant pwdExpiresAt,
            @Param("now") java.time.Instant now);

    long countActiveOpsExcluding(@Param("userId") long userId);

    Integer selectTokenVersion(@Param("id") long id);

    int bumpTokenVersion(@Param("id") long id, @Param("now") java.time.Instant now);
}
