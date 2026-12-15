package com.bookfriend.foundation.mockpay.persistence;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ChannelNonceMapper {

    @Insert("""
            INSERT INTO mp_request_nonces (nonce, expires_at, created_at)
            VALUES (#{nonce}, #{expiresAt}, #{createdAt})
            """)
    int insert(@Param("nonce") String nonce, @Param("expiresAt") LocalDateTime expiresAt,
               @Param("createdAt") LocalDateTime createdAt);

    @Delete("DELETE FROM mp_request_nonces WHERE expires_at < #{now}")
    int deleteExpired(@Param("now") LocalDateTime now);
}
