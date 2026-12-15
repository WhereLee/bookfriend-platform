package com.bookfriend.foundation.flashsale.persistence;

import com.bookfriend.foundation.flashsale.domain.Activity;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ActivityMapper {

    String COLUMNS = """
            id, product_id AS productId, name, discount_bp AS discountBp, quota, sold,
            per_user_limit AS perUserLimit, payment_timeout_minutes AS paymentTimeoutMinutes,
            starts_at AS startsAt, ends_at AS endsAt, status, version
            """;

    @Insert("""
            INSERT INTO fs_activities
                (product_id, name, discount_bp, quota, sold, per_user_limit,
                 payment_timeout_minutes, starts_at, ends_at, status, version, created_at, updated_at)
            VALUES
                (#{productId}, #{name}, #{discountBp}, #{quota}, 0, #{perUserLimit},
                 #{paymentTimeoutMinutes}, #{startsAt}, #{endsAt}, #{status}, 0, #{now}, #{now})
            """)
    void insert(@Param("productId") long productId, @Param("name") String name,
                @Param("discountBp") int discountBp, @Param("quota") int quota,
                @Param("perUserLimit") int perUserLimit,
                @Param("paymentTimeoutMinutes") int paymentTimeoutMinutes,
                @Param("startsAt") LocalDateTime startsAt, @Param("endsAt") LocalDateTime endsAt,
                @Param("status") String status, @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM fs_activities WHERE id = #{id}")
    Activity findById(long id);

    @Select("SELECT " + COLUMNS + " FROM fs_activities ORDER BY id DESC")
    List<Activity> listAll();

    @Select("SELECT " + COLUMNS + """
             FROM fs_activities
            WHERE status = 'ACTIVE' AND ends_at > #{now}
            ORDER BY id
            """)
    List<Activity> listActive(@Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
             FROM fs_activities
            WHERE status = 'SCHEDULED' AND starts_at <= #{now} AND ends_at > #{now}
            ORDER BY id
            """)
    List<Activity> findDueToActivate(@Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
             FROM fs_activities
            WHERE status = 'ACTIVE' AND ends_at <= #{now}
            ORDER BY id
            """)
    List<Activity> findDueToEnd(@Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_activities
            SET status = 'ACTIVE', version = version + 1, updated_at = #{now}
            WHERE status = 'SCHEDULED' AND starts_at <= #{now} AND ends_at > #{now}
            """)
    int activateDue(@Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_activities
            SET status = 'ENDED', version = version + 1, updated_at = #{now}
            WHERE status = 'ACTIVE' AND ends_at <= #{now}
            """)
    int endDue(@Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_activities
            SET sold = sold + 1, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'ACTIVE' AND sold < quota
              AND starts_at <= #{now} AND ends_at > #{now}
            """)
    int trySell(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_activities
            SET sold = sold - 1, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND sold > 0
            """)
    int releaseSold(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_activities
            SET name = #{name}, discount_bp = #{discountBp}, quota = #{quota},
                per_user_limit = #{perUserLimit}, payment_timeout_minutes = #{paymentTimeoutMinutes},
                starts_at = #{startsAt}, ends_at = #{endsAt}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status <> 'ENDED' AND sold <= #{quota}
            """)
    int update(@Param("id") long id, @Param("name") String name,
               @Param("discountBp") int discountBp, @Param("quota") int quota,
               @Param("perUserLimit") int perUserLimit,
               @Param("paymentTimeoutMinutes") int paymentTimeoutMinutes,
               @Param("startsAt") LocalDateTime startsAt, @Param("endsAt") LocalDateTime endsAt,
               @Param("now") LocalDateTime now);

    @Update("""
            UPDATE fs_activities
            SET status = 'ENDED', version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status <> 'ENDED'
            """)
    int endById(@Param("id") long id, @Param("now") LocalDateTime now);
}
