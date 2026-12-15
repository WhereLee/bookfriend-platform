package com.bookfriend.foundation.payment.callback;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface PaymentCallbackNonceMapper {

    @Insert("""
            INSERT INTO pay_callback_nonces (nonce, expires_at, created_at)
            VALUES (#{nonce}, #{expiresAt}, #{createdAt})
            """)
    int insert(@Param("nonce") String nonce, @Param("expiresAt") LocalDateTime expiresAt,
               @Param("createdAt") LocalDateTime createdAt);

    @Delete("DELETE FROM pay_callback_nonces WHERE expires_at < #{cutoff}")
    int deleteExpired(@Param("cutoff") LocalDateTime cutoff);
}
