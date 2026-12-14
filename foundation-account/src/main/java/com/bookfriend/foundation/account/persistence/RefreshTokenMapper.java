package com.bookfriend.foundation.account.persistence;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RefreshTokenMapper {

    @Insert("""
            INSERT INTO acct_refresh_tokens
                (id, user_id, family_id, token_hash, expires_at, ua_hash, ip_hash, created_at)
            VALUES
                (#{id}, #{userId}, #{familyId}, #{tokenHash}, #{expiresAt}, #{uaHash}, #{ipHash}, #{now})
            """)
    void insert(
            @Param("id") String id,
            @Param("userId") long userId,
            @Param("familyId") String familyId,
            @Param("tokenHash") String tokenHash,
            @Param("expiresAt") LocalDateTime expiresAt,
            @Param("uaHash") String uaHash,
            @Param("ipHash") String ipHash,
            @Param("now") LocalDateTime now);

    @Select("""
            SELECT id, user_id AS userId, family_id AS familyId, token_hash AS tokenHash,
                   expires_at AS expiresAt, revoked_at AS revokedAt, replaced_by AS replacedBy,
                   ua_hash AS uaHash, ip_hash AS ipHash, created_at AS createdAt
              FROM acct_refresh_tokens
             WHERE token_hash = #{tokenHash}
            """)
    RefreshTokenRow findByHash(String tokenHash);

    @Update("""
            UPDATE acct_refresh_tokens
               SET revoked_at = #{now}, replaced_by = #{replacedBy}
             WHERE id = #{id} AND revoked_at IS NULL
            """)
    int revokeIfActive(
            @Param("id") String id,
            @Param("replacedBy") String replacedBy,
            @Param("now") LocalDateTime now);

    @Update("UPDATE acct_refresh_tokens SET revoked_at = #{now} WHERE family_id = #{familyId} AND revoked_at IS NULL")
    int revokeFamily(@Param("familyId") String familyId, @Param("now") LocalDateTime now);

    @Update("UPDATE acct_refresh_tokens SET revoked_at = #{now} WHERE user_id = #{userId} AND revoked_at IS NULL")
    int revokeAllByUser(@Param("userId") long userId, @Param("now") LocalDateTime now);

    @Delete("""
            DELETE FROM acct_refresh_tokens
            WHERE expires_at <= #{cutoff}
            ORDER BY expires_at
            LIMIT #{limit}
            """)
    int deleteExpired(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
