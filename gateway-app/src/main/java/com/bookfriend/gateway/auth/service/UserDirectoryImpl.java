package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.port.UserDirectory;
import org.springframework.stereotype.Service;

/** Auth-owned adapter for {@link UserDirectory}. */
@Service
public class UserDirectoryImpl implements UserDirectory {

    private final UserMapper userMapper;

    public UserDirectoryImpl(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Override
    public boolean isOps(long userId) {
        UserRow user = userMapper.selectById(userId);
        return user != null && "OPS".equals(user.getRole()) && "ACTIVE".equals(user.getStatus());
    }

    @Override
    public String emailOf(long userId) {
        UserRow user = userMapper.selectById(userId);
        return user == null ? null : user.getEmail();
    }
}
