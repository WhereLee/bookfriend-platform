package com.bookfriend.foundation.wallet.persistence;

import com.bookfriend.foundation.wallet.domain.WalletAccount;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AccountMapper {

    @Select("""
            SELECT id, user_id AS userId, available_credits AS availableCredits,
                   frozen_credits AS frozenCredits, version
            FROM wlt_accounts WHERE user_id = #{userId}
            """)
    WalletAccount findByUserId(long userId);

    @Insert("""
            INSERT INTO wlt_accounts (user_id, available_credits, frozen_credits, version, created_at, updated_at)
            VALUES (#{userId}, 0, 0, 0, #{now}, #{now})
            """)
    void insert(@Param("userId") long userId, @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("""
            SELECT id, user_id AS userId, available_credits AS availableCredits,
                   frozen_credits AS frozenCredits, version
            FROM wlt_accounts WHERE user_id = #{userId} FOR UPDATE
            """)
    WalletAccount lockByUserId(long userId);

    @Update("""
            UPDATE wlt_accounts
            SET available_credits = available_credits + #{delta}, version = version + 1, updated_at = #{now}
            WHERE user_id = #{userId} AND available_credits + #{delta} >= 0
            """)
    int addAvailable(@Param("userId") long userId, @Param("delta") long delta,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_accounts
            SET available_credits = available_credits - #{amount}, version = version + 1, updated_at = #{now}
            WHERE user_id = #{userId} AND available_credits >= #{amount}
            """)
    int subtractAvailable(@Param("userId") long userId, @Param("amount") long amount,
                          @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_accounts
            SET available_credits = available_credits - #{amount},
                frozen_credits = frozen_credits + #{amount},
                version = version + 1, updated_at = #{now}
            WHERE user_id = #{userId} AND available_credits >= #{amount}
            """)
    int freeze(@Param("userId") long userId, @Param("amount") long amount,
               @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_accounts
            SET frozen_credits = frozen_credits - #{amount},
                available_credits = available_credits + #{amount},
                version = version + 1, updated_at = #{now}
            WHERE user_id = #{userId} AND frozen_credits >= #{amount}
            """)
    int releaseToAvailable(@Param("userId") long userId, @Param("amount") long amount,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_accounts
            SET frozen_credits = frozen_credits - #{frozen},
                version = version + 1, updated_at = #{now}
            WHERE user_id = #{userId} AND frozen_credits >= #{frozen}
            """)
    int consumeFrozen(@Param("userId") long userId, @Param("frozen") long frozen,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE wlt_accounts
            SET available_credits = available_credits - #{amount},
                version = version + 1, updated_at = #{now}
            WHERE user_id = #{userId} AND available_credits >= #{amount}
            """)
    int consumeAvailable(@Param("userId") long userId, @Param("amount") long amount,
                         @Param("now") LocalDateTime now);
}
