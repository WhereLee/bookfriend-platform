package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.port.OpsUserQuery;
import java.util.List;
import org.springframework.stereotype.Service;

/** Auth-owned adapter for {@link OpsUserQuery}: identity columns only, never credentials. */
@Service
public class OpsUserQueryImpl implements OpsUserQuery {

    private final UserMapper userMapper;

    public OpsUserQueryImpl(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Override
    public long countAll() {
        return userMapper.count();
    }

    @Override
    public long countDisabled() {
        return userMapper.countDisabled();
    }

    @Override
    public Page page(String query, Long beforeId, int limit) {
        List<UserRow> rows = userMapper.selectForOps(escapeLike(query), beforeId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<UserRow> page = hasMore ? rows.subList(0, limit) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page(page.stream().map(OpsUserQueryImpl::summary).toList(), next);
    }

    /** OPS-16: escape LIKE wildcards so a term like "%" cannot scan the whole table. */
    private static String escapeLike(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        return query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static UserSummary summary(UserRow row) {
        return new UserSummary(row.getId(), row.getEmail(), row.getRole(), row.getStatus(), row.getCreatedAt());
    }
}
