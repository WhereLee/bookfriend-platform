package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.gateway.model.OpsRequestRow;
import com.bookfriend.gateway.port.OpsRequestQuery;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Gateway-owned adapter for {@link OpsRequestQuery}: reads {@code chat_requests}, never content. */
@Service
public class OpsRequestQueryImpl implements OpsRequestQuery {

    private final ChatRequestMapper chatRequestMapper;

    public OpsRequestQueryImpl(ChatRequestMapper chatRequestMapper) {
        this.chatRequestMapper = chatRequestMapper;
    }

    @Override
    public long countBetween(Instant from, Instant to) {
        return chatRequestMapper.countBetween(from, to);
    }

    @Override
    public long countErrorsBetween(Instant from, Instant to) {
        return chatRequestMapper.countErrorsBetween(from, to);
    }

    @Override
    public Page page(Long userId, String status, String model, String requestId, Long beforeId, int limit) {
        List<OpsRequestRow> rows =
                chatRequestMapper.selectForOps(userId, status, model, requestId, beforeId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<OpsRequestRow> page = hasMore ? rows.subList(0, limit) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page(page.stream().map(OpsRequestQueryImpl::summary).toList(), next);
    }

    private static RequestSummary summary(OpsRequestRow row) {
        return new RequestSummary(
                row.getId(),
                row.getRequestId(),
                row.getUserId(),
                row.getModel(),
                row.isStream(),
                row.getStatus(),
                row.getSettleStatus(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros(),
                row.getUsageSource(),
                row.getErrorCode(),
                row.getCreatedAt(),
                row.getFinishedAt());
    }
}
