package com.bookfriend.foundation.core.ops;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface OpsSummaryMapper {

    @Select("SELECT COUNT(*) FROM common_outbox WHERE status = 'NEW'")
    long pendingOutbox();

    @Select("SELECT COUNT(*) FROM common_outbox WHERE status = 'DEAD'")
    long deadOutbox();

    @Select("SELECT COUNT(*) FROM common_consumed_events")
    long consumedEvents();

    @Select("SELECT COALESCE((SELECT status FROM recon_reports ORDER BY id DESC LIMIT 1), 'NONE')")
    String latestReconStatus();

    @Select("""
            SELECT CAST(COALESCE(
                UNIX_TIMESTAMP((SELECT run_at FROM recon_reports
                                WHERE status = 'OK' ORDER BY id DESC LIMIT 1)), 0) AS SIGNED)
            """)
    long latestReconOkEpochSeconds();

    @Select("""
            SELECT COUNT(*) FROM recon_reports
            WHERE status = 'MISMATCH' AND created_at >= NOW() - INTERVAL 1 DAY
            """)
    long recentReconMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM qt_reservations r
            LEFT JOIN qt_usages u ON u.reservation_no = r.reservation_no
            WHERE r.status IN ('EXPIRED','RELEASED') AND u.id IS NULL
              AND r.settled_at IS NOT NULL AND r.settled_at < NOW() - INTERVAL 10 MINUTE
            """)
    long unreportedExpiredReservations();
}
