package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.gateway.model.ChatRequestViewRow;
import com.bookfriend.gateway.gateway.model.ChatUsageFailedRow;
import com.bookfriend.gateway.gateway.model.ChatUsageModelRow;
import com.bookfriend.gateway.port.ReaderUsageQuery;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Gateway-owned adapter for {@link ReaderUsageQuery}: reads {@code chat_requests} only. */
@Service
public class ReaderUsageQueryImpl implements ReaderUsageQuery {

    private final ChatRequestMapper chatRequestMapper;

    public ReaderUsageQueryImpl(ChatRequestMapper chatRequestMapper) {
        this.chatRequestMapper = chatRequestMapper;
    }

    @Override
    public Page pageForUser(long userId, Long beforeId, int limit) {
        List<ChatRequestViewRow> rows = chatRequestMapper.selectByUser(userId, beforeId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<ChatRequestViewRow> page = hasMore ? rows.subList(0, limit) : rows;
        List<RequestDetail> items =
                page.stream().map(ReaderUsageQueryImpl::detail).toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page(items, next);
    }

    @Override
    public RequestDetail detailForUser(long userId, String requestId) {
        ChatRequestViewRow row = chatRequestMapper.selectDetailByRequestId(userId, requestId);
        return row == null ? null : detail(row);
    }

    @Override
    public List<RequestDetail> recentForUser(long userId, int limit) {
        return chatRequestMapper.selectByUser(userId, null, limit).stream()
                .map(ReaderUsageQueryImpl::detail)
                .toList();
    }

    @Override
    public List<ModelUsage> modelUsage(long userId, Instant from, Instant to) {
        return chatRequestMapper.sumByModel(userId, from, to).stream()
                .map(ReaderUsageQueryImpl::modelUsage)
                .toList();
    }

    @Override
    public List<ClientUsage> clientUsage(long userId, Instant from, Instant to) {
        return chatRequestMapper.sumByClient(userId, from, to).stream()
                .map(row -> new ClientUsage(
                        row.getClientFeature(), row.getRequests(), row.getFailedRequests(), row.getCostMicros()))
                .toList();
    }

    @Override
    public List<DailyUsage> dailyUsage(long userId, Instant from, Instant to, int offsetMinutes) {
        return chatRequestMapper.sumDaily(userId, from, to, offsetMinutes).stream()
                .map(row -> new DailyUsage(row.getDay(), row.getRequests(), row.getCostMicros()))
                .toList();
    }

    @Override
    public FailedStats failedStats(long userId, Instant from, Instant to) {
        ChatUsageFailedRow row = chatRequestMapper.failedStats(userId, from, to);
        if (row == null) {
            return new FailedStats(0L, 0L, 0L, 0L);
        }
        return new FailedStats(
                row.getFailedCount(), row.getChargedCount(), row.getReleasedCount(), row.getChargedMicros());
    }

    @Override
    public long sumCost(long userId, Instant from, Instant to) {
        return chatRequestMapper.sumCost(userId, from, to);
    }

    private static ModelUsage modelUsage(ChatUsageModelRow row) {
        return new ModelUsage(
                row.getModel(),
                row.getRequests(),
                row.getFailedRequests(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros());
    }

    private static RequestDetail detail(ChatRequestViewRow row) {
        return new RequestDetail(
                row.getId(),
                row.getRequestId(),
                row.getModel(),
                row.isStream(),
                row.getStatus(),
                row.getSettleStatus(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros(),
                row.getUsageSource(),
                row.getErrorCode(),
                row.getTtftMs(),
                row.getTotalMs(),
                row.getCreatedAt(),
                row.getFinishedAt(),
                row.getHoldMicros(),
                row.getPriceRuleId(),
                row.getInputUnitPrice(),
                row.getOutputUnitPrice());
    }
}
