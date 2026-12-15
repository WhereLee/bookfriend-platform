package com.bookfriend.foundation.flashsale.persistence;

import com.bookfriend.foundation.flashsale.domain.Allocation;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AllocationMapper {

    @Insert("""
            INSERT INTO fs_allocations (activity_id, user_id, order_id, status, created_at, updated_at)
            VALUES (#{activityId}, #{userId}, #{orderId}, 'ACTIVE', #{now}, #{now})
            """)
    void insert(@Param("activityId") long activityId, @Param("userId") long userId,
                @Param("orderId") long orderId, @Param("now") LocalDateTime now);

    @Select("""
            SELECT id, activity_id AS activityId, user_id AS userId, order_id AS orderId, status
            FROM fs_allocations WHERE order_id = #{orderId}
            """)
    Allocation findByOrderId(long orderId);

    @Update("""
            UPDATE fs_allocations
            SET status = 'RELEASED', released_at = #{now}, release_reason = #{reason},
                updated_at = #{now}
            WHERE order_id = #{orderId} AND status = 'ACTIVE'
            """)
    int markReleased(@Param("orderId") long orderId, @Param("reason") String reason,
                     @Param("now") LocalDateTime now);

    @Select("""
            SELECT COUNT(*) FROM fs_allocations
            WHERE activity_id = #{activityId} AND status = 'ACTIVE'
            """)
    long countActiveByActivity(long activityId);

    @Select("""
            SELECT COUNT(*) FROM fs_allocations
            WHERE activity_id = #{activityId} AND status = 'RELEASED'
            """)
    long countReleasedByActivity(long activityId);

    @Select("""
            SELECT COUNT(*) FROM fs_allocations
            WHERE activity_id = #{activityId} AND status = 'RELEASED' AND release_reason = #{reason}
            """)
    long countReleasedByReason(@Param("activityId") long activityId, @Param("reason") String reason);
}
