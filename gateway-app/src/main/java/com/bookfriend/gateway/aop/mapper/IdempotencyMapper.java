package com.bookfriend.gateway.aop.mapper;

import com.bookfriend.gateway.aop.model.IdempotencyRow;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code idempotency_keys} consumed by the {@code @Idempotent} aspect. */
@Mapper
public interface IdempotencyMapper {

    int insertReserve(
            @Param("userId") long userId,
            @Param("scope") String scope,
            @Param("keyHash") String keyHash,
            @Param("requestHash") String requestHash,
            @Param("status") String status,
            @Param("expiresAt") Instant expiresAt,
            @Param("now") Instant now);

    IdempotencyRow select(@Param("userId") long userId, @Param("scope") String scope, @Param("keyHash") String keyHash);

    int markCompleted(
            @Param("userId") long userId,
            @Param("scope") String scope,
            @Param("keyHash") String keyHash,
            @Param("responseStatus") int responseStatus,
            @Param("responseJson") String responseJson,
            @Param("now") Instant now);

    int markFailed(
            @Param("userId") long userId,
            @Param("scope") String scope,
            @Param("keyHash") String keyHash,
            @Param("now") Instant now);

    /** Atomically re-claims a previously failed attempt (instead of delete+insert, avoiding gap locks). */
    int reacquireFailed(
            @Param("userId") long userId,
            @Param("scope") String scope,
            @Param("keyHash") String keyHash,
            @Param("requestHash") String requestHash,
            @Param("expiresAt") Instant expiresAt,
            @Param("now") Instant now);

    int deleteExpired(@Param("now") Instant now);
}
