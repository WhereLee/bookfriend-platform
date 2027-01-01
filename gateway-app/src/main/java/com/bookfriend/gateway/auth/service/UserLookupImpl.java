package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.port.UserLookup;
import org.springframework.stereotype.Service;

/** Auth-owned adapter for {@link UserLookup}. */
@Service
public class UserLookupImpl implements UserLookup {

    private final UserMapper userMapper;

    public UserLookupImpl(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Override
    public boolean exists(long userId) {
        return userMapper.selectById(userId) != null;
    }
}
