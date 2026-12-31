package com.bookfriend.gateway.gateway.upstream.mapper;

import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code upstream_channels}. SQL lives in {@code mapper/gateway/UpstreamChannelMapper.xml}. */
@Mapper
public interface UpstreamChannelMapper {

    List<UpstreamChannelRow> selectActive();

    List<UpstreamChannelRow> selectAll();

    UpstreamChannelRow selectById(@Param("id") long id);

    int insert(UpstreamChannelRow row);

    int update(UpstreamChannelRow row);
}
