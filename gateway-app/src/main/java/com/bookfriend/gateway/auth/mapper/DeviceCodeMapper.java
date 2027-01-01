package com.bookfriend.gateway.auth.mapper;

import com.bookfriend.gateway.auth.model.DeviceCodeRow;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code device_codes}. SQL lives in {@code mapper/auth/DeviceCodeMapper.xml}. */
@Mapper
public interface DeviceCodeMapper {

    int insert(DeviceCodeRow row);

    DeviceCodeRow selectByUserCode(@Param("userCode") String userCode);

    DeviceCodeRow selectByDeviceCodeHash(@Param("deviceCodeHash") String deviceCodeHash);

    int approve(@Param("userCode") String userCode, @Param("userId") long userId, @Param("now") Instant now);

    int consume(@Param("deviceCodeHash") String deviceCodeHash, @Param("now") Instant now);

    int markPolled(@Param("deviceCodeHash") String deviceCodeHash, @Param("now") Instant now);

    int revokeApprovedByUser(@Param("userId") long userId, @Param("now") Instant now);

    /** Marks pending/approved codes past their expiry as EXPIRED (retention job). */
    int markExpired(@Param("now") Instant now);

    int deleteStale(@Param("before") Instant before);
}
