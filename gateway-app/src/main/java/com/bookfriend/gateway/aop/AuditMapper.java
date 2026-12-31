package com.bookfriend.gateway.aop;

import com.bookfriend.gateway.aop.model.AuditLogRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code audit_logs} (append-only; ops reads use filtered keyset pages). */
@Mapper
public interface AuditMapper {

    int insert(
            @Param("actorType") String actorType,
            @Param("actorId") String actorId,
            @Param("action") String action,
            @Param("targetType") String targetType,
            @Param("targetId") String targetId,
            @Param("beforeJson") String beforeJson,
            @Param("afterJson") String afterJson,
            @Param("traceId") String traceId,
            @Param("now") Instant now);

    List<AuditLogRow> selectPage(
            @Param("actorId") String actorId,
            @Param("action") String action,
            @Param("targetType") String targetType,
            @Param("targetId") String targetId,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);
}
