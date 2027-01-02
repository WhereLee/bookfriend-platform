package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.metering.model.PriceSnapshot;
import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Persists the lifecycle of a chat request; deliberately has no access to prompt/response text. */
@Service
public class ChatRequestRecorder {

    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_UPSTREAM_FAILED = "UPSTREAM_FAILED";
    public static final String STATUS_CLIENT_CANCELLED = "CLIENT_CANCELLED";
    public static final String STATUS_TIMEOUT = "TIMEOUT";
    public static final String USAGE_SOURCE_UPSTREAM = "UPSTREAM";
    public static final String USAGE_SOURCE_ESTIMATED = "ESTIMATED";

    private final ChatRequestMapper mapper;
    private final Clock clock;

    public ChatRequestRecorder(ChatRequestMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    public void admit(
            String requestId,
            AuthPrincipal principal,
            String clientFeature,
            String model,
            boolean stream,
            PriceSnapshot price,
            Micros holdMicros,
            String estimatorVersion) {
        mapper.insert(
                requestId,
                principal.userId(),
                AuthPrincipal.TOKEN_TYPE_SERVICE.equals(principal.tokenType()) ? principal.tokenId() : null,
                clientFeature,
                model,
                stream,
                holdMicros.amount(),
                price.priceRuleId(),
                price.inputUnitPrice(),
                price.outputUnitPrice(),
                estimatorVersion,
                clock.instant());
    }

    public void markStreaming(String requestId, long channelId, int upstreamStatus) {
        mapper.markStreaming(requestId, channelId, upstreamStatus);
    }

    public int markSettled(
            String requestId,
            String status,
            String errorCode,
            String usageSource,
            Integer promptTokens,
            Integer completionTokens,
            long costMicros,
            String estimatorVersion,
            Integer ttftMs,
            int totalMs,
            int upstreamStatus) {
        return mapper.markSettled(
                requestId,
                status,
                errorCode,
                usageSource,
                promptTokens,
                completionTokens,
                costMicros,
                estimatorVersion,
                ttftMs,
                totalMs,
                upstreamStatus,
                clock.instant());
    }

    public int markReleased(
            String requestId, String status, String errorCode, Integer ttftMs, int totalMs, Integer upstreamStatus) {
        return mapper.markReleased(requestId, status, errorCode, ttftMs, totalMs, upstreamStatus, clock.instant());
    }

    public int markClosedWithUsage(
            String requestId,
            String status,
            String errorCode,
            String usageSource,
            Integer promptTokens,
            Integer completionTokens,
            String estimatorVersion,
            Integer ttftMs,
            int totalMs,
            Integer upstreamStatus) {
        return mapper.markClosedWithUsage(
                requestId,
                status,
                errorCode,
                usageSource,
                promptTokens,
                completionTokens,
                estimatorVersion,
                ttftMs,
                totalMs,
                upstreamStatus,
                clock.instant());
    }

    public int markSettleFailed(String requestId, String errorCode) {
        return mapper.markSettleFailed(requestId, errorCode);
    }

    public Instant now() {
        return clock.instant();
    }
}
