package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.KbInteractionRow;
import com.bookfriend.gateway.support.model.KbInteractionStatsRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Append-only knowledge-base analytics rows and their aggregate counters. */
@Mapper
public interface KbInteractionMapper {

    int insert(KbInteractionRow row);

    KbInteractionStatsRow selectStats(@Param("windowMinutes") int windowMinutes);
}
