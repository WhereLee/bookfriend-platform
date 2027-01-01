package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.gateway.model.ChatRequestViewRow;
import com.bookfriend.gateway.port.RequestEvidenceQuery;
import org.springframework.stereotype.Service;

/** Gateway-owned adapter for {@link RequestEvidenceQuery}. */
@Service
public class RequestEvidenceQueryImpl implements RequestEvidenceQuery {

    private final ChatRequestMapper chatRequestMapper;

    public RequestEvidenceQueryImpl(ChatRequestMapper chatRequestMapper) {
        this.chatRequestMapper = chatRequestMapper;
    }

    @Override
    public RequestSnapshot findRequest(long userId, String requestId) {
        ChatRequestViewRow row = chatRequestMapper.selectDetailByRequestId(userId, requestId);
        if (row == null) {
            return null;
        }
        return new RequestSnapshot(
                row.getRequestId(),
                row.getModel(),
                row.getStatus(),
                row.getSettleStatus(),
                row.getPromptTokens(),
                row.getCompletionTokens(),
                row.getCostMicros(),
                row.getUsageSource(),
                row.getErrorCode(),
                row.getCreatedAt());
    }
}
