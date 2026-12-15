package com.bookfriend.foundation.common.audit;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AuditMapper {

    String COLUMNS = """
            id, actor_type AS actorType, actor_id AS actorId, action,
            target_type AS targetType, target_id AS targetId, request_id AS requestId,
            detail_json AS detailJson, created_at AS createdAt
            """;

    @Select("SELECT COUNT(*) FROM common_audit WHERE action = #{action}")
    int countByAction(String action);

    @Select("<script>SELECT " + COLUMNS + " FROM common_audit WHERE 1 = 1"
            + "<if test='actorType != null'> AND actor_type = #{actorType}</if>"
            + "<if test='actorId != null'> AND actor_id = #{actorId}</if>"
            + "<if test='action != null'> AND action = #{action}</if>"
            + "<if test='targetType != null'> AND target_type = #{targetType}</if>"
            + "<if test='targetId != null'> AND target_id = #{targetId}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    java.util.List<AuditRecord> search(@Param("actorType") String actorType,
                                       @Param("actorId") Long actorId,
                                       @Param("action") String action,
                                       @Param("targetType") String targetType,
                                       @Param("targetId") Long targetId,
                                       @Param("from") LocalDateTime from,
                                       @Param("to") LocalDateTime to,
                                       @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM common_audit WHERE 1 = 1"
            + "<if test='actorType != null'> AND actor_type = #{actorType}</if>"
            + "<if test='actorId != null'> AND actor_id = #{actorId}</if>"
            + "<if test='action != null'> AND action = #{action}</if>"
            + "<if test='targetType != null'> AND target_type = #{targetType}</if>"
            + "<if test='targetId != null'> AND target_id = #{targetId}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + "</script>")
    long countSearch(@Param("actorType") String actorType, @Param("actorId") Long actorId,
                     @Param("action") String action, @Param("targetType") String targetType,
                     @Param("targetId") Long targetId, @Param("from") LocalDateTime from,
                     @Param("to") LocalDateTime to);

    @Insert("""
            INSERT INTO common_audit
                (actor_type, actor_id, action, target_type, target_id, request_id, ip_hash,
                 before_hash, after_hash, detail_json, created_at)
            VALUES
                (#{actorType}, #{actorId}, #{action}, #{targetType}, #{targetId}, #{requestId},
                 NULL, NULL, NULL, #{detailJson}, #{now})
            """)
    void insert(@Param("actorType") String actorType, @Param("actorId") long actorId,
                @Param("action") String action, @Param("targetType") String targetType,
                @Param("targetId") long targetId, @Param("requestId") String requestId,
                @Param("detailJson") String detailJson, @Param("now") LocalDateTime now);
}
