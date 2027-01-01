package com.bookfriend.gateway.auth.mapper;

import com.bookfriend.gateway.auth.model.ServiceTokenRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code service_tokens}. SQL lives in {@code mapper/auth/ServiceTokenMapper.xml}. */
@Mapper
public interface ServiceTokenMapper {

    int insert(ServiceTokenRow row);

    ServiceTokenRow selectById(@Param("id") long id);

    ServiceTokenRow selectByTokenHash(@Param("tokenHash") String tokenHash);

    List<ServiceTokenRow> selectByUserId(@Param("userId") long userId);

    long countActiveByUser(@Param("userId") long userId);

    int revoke(@Param("id") long id, @Param("userId") long userId, @Param("now") Instant now);

    int touchLastUsed(@Param("id") long id, @Param("now") Instant now, @Param("olderThan") Instant olderThan);
}
