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
}
