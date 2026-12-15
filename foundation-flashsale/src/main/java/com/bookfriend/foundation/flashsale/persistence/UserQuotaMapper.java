package com.bookfriend.foundation.flashsale.persistence;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserQuotaMapper {

    @Insert("""
            INSERT INTO fs_user_quotas (activity_id, user_id, used, limit_snapshot, updated_at)
            VALUES (#{activityId}, #{userId}, 1, #{limitSnapshot}, #{now})
            """)
    void insertInitial(@Param("activityId") long activityId, @Param("userId") long userId,
                       @Param("limitSnapshot") int limitSnapshot, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_user_quotas
            SET used = used + 1, updated_at = #{now}
            WHERE activity_id = #{activityId} AND user_id = #{userId}
              AND used < IF(limit_snapshot > 0, limit_snapshot, #{limit})
            """)
    int incrementIfBelow(@Param("activityId") long activityId, @Param("userId") long userId,
                         @Param("limit") int limit, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_user_quotas
            SET used = used - 1, updated_at = #{now}
            WHERE activity_id = #{activityId} AND user_id = #{userId} AND used > 0
            """)
    int releaseUsed(@Param("activityId") long activityId, @Param("userId") long userId,
                    @Param("now") LocalDateTime now);
    @Select("""
            SELECT used FROM fs_user_quotas
            WHERE activity_id = #{activityId} AND user_id = #{userId}
            """)
    Integer findUsed(@Param("activityId") long activityId, @Param("userId") long userId);
}
