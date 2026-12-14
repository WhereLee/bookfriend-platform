package com.bookfriend.foundation.common.audit;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AuditMapper {

    @Select("SELECT COUNT(*) FROM common_audit WHERE action = #{action}")
    int countByAction(String action);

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
