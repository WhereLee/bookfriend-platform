package com.bookfriend.gateway.auth.mapper;

import com.bookfriend.gateway.auth.model.RefreshTokenRow;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code refresh_tokens}. SQL lives in {@code mapper/auth/RefreshTokenMapper.xml}. */
@Mapper
public interface RefreshTokenMapper {

    int insert(RefreshTokenRow row);

    RefreshTokenRow selectByTokenHash(@Param("tokenHash") String tokenHash);

    int markRotated(@Param("oldHash") String oldHash, @Param("newHash") String newHash, @Param("now") Instant now);

    int revokeFamily(@Param("familyId") String familyId, @Param("now") Instant now);

    int revokeAllByUser(@Param("userId") long userId, @Param("now") Instant now);

    int revokeFamilyForUser(
            @Param("userId") long userId, @Param("familyId") String familyId, @Param("now") Instant now);

    int deleteStale(@Param("before") Instant before);

    java.util.List<com.bookfriend.gateway.auth.model.RefreshTokenSessionRow> selectActiveSessions(
            @Param("userId") long userId, @Param("now") Instant now);
}
