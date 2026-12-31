package com.bookfriend.gateway.notify.mapper;

import com.bookfriend.gateway.notify.model.OutboundMessageRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for the mock outbound channel inbox. */
@Mapper
public interface OutboundMessageMapper {

    int insert(OutboundMessageRow row);

    List<OutboundMessageRow> selectRecent(@Param("limit") int limit);
}
