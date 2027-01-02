package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.KbInteractionRow;
import com.bookfriend.gateway.support.model.KbInteractionStatsRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Append-only knowledge-base analytics rows and their aggregate counters. */
@Mapper
public interface KbInteractionMapper {

    int insert(KbInteractionRow row);

    /**
     * SUP-22: all KB counters come from detail rows ({@code kb_interactions}) with an optional
     * lower time bound ({@code since == null} means all time), so helpfulness and deflection
     * share one source of truth.
     */
    KbInteractionStatsRow selectStats(
            @Param("windowMinutes") int windowMinutes, @Param("since") java.time.Instant since);

    /** SUP-20: deletes up to {@code limit} interaction rows older than {@code before}. */
    int deleteOlderThan(@Param("before") java.time.Instant before, @Param("limit") int limit);
}
