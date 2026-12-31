package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.AssistantRunRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Audit rows for assistant generations (summary / draft / suggested actions). */
@Mapper
public interface AssistantRunMapper {

    int insert(AssistantRunRow row);

    AssistantRunRow selectById(@Param("id") long id);

    List<AssistantRunRow> listByTicket(@Param("ticketId") long ticketId, @Param("limit") int limit);
}
