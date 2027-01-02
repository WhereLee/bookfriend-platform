package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.AdoptedDraftRow;
import com.bookfriend.gateway.support.model.AssistantRunRow;
import com.bookfriend.gateway.support.model.AssistantStatsRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Audit rows for assistant generations (summary / draft / suggested actions). */
@Mapper
public interface AssistantRunMapper {

    int insert(AssistantRunRow row);

    AssistantRunRow selectById(@Param("id") long id);

    /** SUP-14: atomically marks a DRAFT run adopted; returns 0 when already adopted. */
    int claimAdoption(@Param("id") long id, @Param("adoptedBy") long adoptedBy, @Param("now") Instant now);

    List<AssistantRunRow> listByTicket(@Param("ticketId") long ticketId, @Param("limit") int limit);

    AssistantStatsRow selectStats();

    /** Ops replies that recorded assistant_run_id, paired with the draft output they adopted. */
    List<AdoptedDraftRow> listAdoptedDrafts();
}
