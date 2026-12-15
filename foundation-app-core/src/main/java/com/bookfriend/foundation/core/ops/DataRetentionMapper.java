package com.bookfriend.foundation.core.ops;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface DataRetentionMapper {

    @Delete("""
            DELETE FROM common_outbox
            WHERE status = 'PUBLISHED' AND published_at IS NOT NULL AND published_at < #{cutoff}
            LIMIT #{limit}
            """)
    int deletePublishedOutbox(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    @Delete("""
            DELETE FROM common_consumed_events
            WHERE consumed_at < #{cutoff}
            LIMIT #{limit}
            """)
    int deleteConsumedEvents(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    @Delete("""
            DELETE FROM common_audit
            WHERE created_at < #{cutoff}
            LIMIT #{limit}
            """)
    int deleteAudit(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);

    @Delete("""
            DELETE FROM recon_reports
            WHERE created_at < #{cutoff}
            LIMIT #{limit}
            """)
    int deleteReconReports(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
