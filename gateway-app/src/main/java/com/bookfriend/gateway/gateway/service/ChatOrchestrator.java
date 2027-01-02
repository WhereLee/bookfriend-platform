package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.api.OpenAiErrorResponse;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.common.trace.TraceContext;
import com.bookfriend.gateway.config.AdmissionProperties;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.admission.AdmissionGate;
import com.bookfriend.gateway.gateway.admission.AdmissionLease;
import com.bookfriend.gateway.gateway.sse.SseEventInspector;
import com.bookfriend.gateway.gateway.sse.SseEventReader;
import com.bookfriend.gateway.gateway.upstream.ChannelGuard;
import com.bookfriend.gateway.gateway.upstream.UpstreamClient;
import com.bookfriend.gateway.gateway.upstream.UpstreamClient.UpstreamResponse;
import com.bookfriend.gateway.gateway.upstream.UpstreamProperties;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.bookfriend.gateway.metering.model.PriceSnapshot;
import com.bookfriend.gateway.metering.service.CompletionEstimator;
import com.bookfriend.gateway.metering.service.CostCalculator;
import com.bookfriend.gateway.metering.service.PricingService;
import com.bookfriend.gateway.metering.service.TokenEstimator;
import com.bookfriend.gateway.port.EntitlementQuery;
import com.bookfriend.gateway.port.UsageDiffRecorder;
import com.bookfriend.gateway.wallet.service.SettleInvariantViolationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Request path for {@code POST /v1/chat/completions}: validate, price, admit (hold), relay upstream
 * bytes transparently, then settle (or release) and record the lifecycle in {@code chat_requests}.
 */
@Service
public class ChatOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ChatOrchestrator.class);
    private static final String REQUEST_ID_PREFIX = "bfreq_";
    private static final int MAX_MODEL_LENGTH = 64;
    private static final int MAX_NONSTREAM_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_UPSTREAM_ERROR_BYTES = 64 * 1024;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 300;
    private static final byte[] HEARTBEAT_EVENT = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTENT_MARKER = "\"content\"".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ARGUMENTS_MARKER = "\"arguments\"".getBytes(StandardCharsets.US_ASCII);
    private static final ScheduledExecutorService WATCHDOG_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "bf-stream-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    private final ChannelCatalog catalog;
    private final ChannelRouter router;
    private final ChannelGuard guard;
    private final UpstreamClient upstreamClient;
    private final ChatRequestRecorder recorder;
    private final ChatAdmissionService admissionService;
    private final ChatBillingService billingService;
    private final PricingService pricingService;
    private final EntitlementQuery entitlementQuery;
    private final AdmissionGate admissionGate;
    private final UsageDiffRecorder usageDiffRecorder;
    private final GatewayMetrics metrics;
    private final ObjectMapper objectMapper;
    private final GatewayProperties gatewayProperties;
    private final UpstreamProperties upstreamProperties;
    private final AdmissionProperties admissionProperties;
    private final Clock clock;

    public ChatOrchestrator(
            ChannelCatalog catalog,
            ChannelRouter router,
            ChannelGuard guard,
            UpstreamClient upstreamClient,
            ChatRequestRecorder recorder,
            ChatAdmissionService admissionService,
            ChatBillingService billingService,
            PricingService pricingService,
            EntitlementQuery entitlementQuery,
            AdmissionGate admissionGate,
            UsageDiffRecorder usageDiffRecorder,
            GatewayMetrics metrics,
            ObjectMapper objectMapper,
            GatewayProperties gatewayProperties,
            UpstreamProperties upstreamProperties,
            AdmissionProperties admissionProperties,
            Clock clock) {
        this.catalog = catalog;
        this.router = router;
        this.guard = guard;
        this.upstreamClient = upstreamClient;
        this.recorder = recorder;
        this.admissionService = admissionService;
        this.billingService = billingService;
        this.pricingService = pricingService;
        this.entitlementQuery = entitlementQuery;
        this.admissionGate = admissionGate;
        this.usageDiffRecorder = usageDiffRecorder;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.gatewayProperties = gatewayProperties;
        this.upstreamProperties = upstreamProperties;
        this.admissionProperties = admissionProperties;
        this.clock = clock;
    }

    public void handle(byte[] rawBody, AuthPrincipal principal, String rawClientFeature, HttpServletResponse response)
            throws IOException {
        long startedNanos = System.nanoTime();
        ParsedRequest request = parse(rawBody);
        List<ChannelBinding> candidates = catalog.channelsForModel(request.model());
        if (candidates.isEmpty()) {
            throw new ApiException(ErrorCode.MODEL_NOT_FOUND, "模型不存在");
        }
        ModelSpec spec = resolveModelSpec(candidates, request.model());
        // MONEY-7: one entitlement snapshot per request feeds both the model whitelist check and
        // the admission limits (instead of re-reading subscription/plan at each check).
        EntitlementQuery.EntitlementSnapshot entitlement = entitlementQuery.snapshot(principal.userId());
        if (!entitlement.allowsModel(request.model())) {
            throw new ApiException(ErrorCode.MODEL_NOT_ALLOWED, "当前套餐不可使用该模型");
        }
        PriceSnapshot price = pricingService.resolveEffective(request.model());
        long promptEstimate = TokenEstimator.estimatePrompt(request.root(), objectMapper);
        long maxOutputTokens = effectiveMaxOutputTokens(spec, request.maxTokens());
        if (promptEstimate > spec.contextWindow()) {
            throw new ApiException(ErrorCode.CONTEXT_WINDOW_EXCEEDED, "上下文超过模型窗口");
        }
        Micros holdMicros =
                CostCalculator.cost(promptEstimate, maxOutputTokens, price.inputUnitPrice(), price.outputUnitPrice());
        if (holdMicros.amount() > gatewayProperties.getBilling().getMaxHoldMicros()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "max_tokens 过大，所需冻结额度超过单次上限");
        }
        String clientFeature = sanitizeClientFeature(rawClientFeature);
        String requestId = REQUEST_ID_PREFIX + Tokens.randomHex(13);
        // MONEY-15: reserve prompt + capped output tokens against TPM so a large max_tokens does
        // not exhaust the whole per-minute token budget with a single request.
        int reserveCap = admissionProperties.getTpmReserveMaxOutputTokens();
        long reservedTokens =
                promptEstimate + (reserveCap > 0 ? Math.min(maxOutputTokens, reserveCap) : maxOutputTokens);
        AdmissionLease lease = admissionGate.acquire(principal.userId(), reservedTokens, entitlement.limits());
        Integer actualTokens = null;
        try {
            try {
                admissionService.admit(
                        requestId, principal, clientFeature, request.model(), request.stream(), price, holdMicros);
            } catch (ApiException e) {
                metrics.requestCompleted(
                        request.model(), "REJECTED", e.errorCode().code());
                log.warn(
                        "chat request rejected at admission",
                        StructuredArguments.kv("event", "chat_request_failed"),
                        StructuredArguments.kv("outcome", "rejected"),
                        StructuredArguments.kv("requestId", requestId),
                        StructuredArguments.kv("stage", "admission"),
                        StructuredArguments.kv("errorCode", e.errorCode().code()));
                throw e;
            }
            log.info(
                    "chat request admitted",
                    StructuredArguments.kv("event", "chat_request_admitted"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("requestId", requestId),
                    StructuredArguments.kv("userId", principal.userId()),
                    StructuredArguments.kv("model", request.model()),
                    StructuredArguments.kv("stream", request.stream()),
                    StructuredArguments.kv("clientFeature", clientFeature),
                    StructuredArguments.kv("promptEstimate", promptEstimate),
                    StructuredArguments.kv("holdMicros", holdMicros.amount()),
                    StructuredArguments.kv("priceRuleId", price.priceRuleId()));
            actualTokens = runUpstream(
                    requestId,
                    principal,
                    request,
                    spec,
                    price,
                    promptEstimate,
                    response,
                    startedNanos,
                    catalog.channelsForModel(request.model()));
        } finally {
            admissionGate.release(lease, actualTokens);
        }
    }

    private Integer runUpstream(
            String requestId,
            AuthPrincipal principal,
            ParsedRequest request,
            ModelSpec spec,
            PriceSnapshot price,
            long promptEstimate,
            HttpServletResponse response,
            long startedNanos,
            List<ChannelBinding> candidates)
            throws IOException {
        List<ChannelBinding> ordered = router.order(candidates);
        if (ordered.isEmpty()) {
            // All channels were removed between admission and dispatch: release the hold and fail
            // cleanly instead of ArithmeticException (modulo by zero) leaving the request stuck.
            releaseFunds(
                    requestId,
                    principal.userId(),
                    ChatRequestRecorder.STATUS_UPSTREAM_FAILED,
                    ErrorCode.UPSTREAM_ERROR.code(),
                    503,
                    null,
                    elapsedMs(startedNanos));
            throw new ApiException(ErrorCode.UPSTREAM_ERROR, "上游通道暂不可用");
        }
        int maxAttempts = 1 + upstreamProperties.getRetryMaxAttempts();
        ApiException lastError = null;
        Integer lastUpstreamStatus = null;
        for (int attemptIndex = 0; attemptIndex < maxAttempts; attemptIndex++) {
            ChannelBinding binding = ordered.get(attemptIndex % ordered.size());
            int attemptNumber = attemptIndex + 1;
            UpstreamChannelRow channel = binding.channel();
            CircuitBreaker breaker = guard.breaker(channel.getId());
            if (!breaker.tryAcquirePermission()) {
                lastError = new ApiException(ErrorCode.UPSTREAM_ERROR, "上游通道暂不可用，请稍后重试");
                continue;
            }
            Bulkhead bulkhead = guard.bulkhead(channel.getId(), channel.getMaxConcurrency());
            if (!bulkhead.tryAcquirePermission()) {
                breaker.releasePermission();
                lastError = new ApiException(ErrorCode.UPSTREAM_ERROR, "上游通道繁忙，请稍后重试");
                continue;
            }
            long attemptStart = System.nanoTime();
            boolean breakerSettled = false;
            boolean channelSlot = false;
            try {
                boolean slot;
                try {
                    slot = admissionGate.tryAcquireChannel(channel.getId(), channel.getMaxConcurrency());
                } catch (ApiException gateError) {
                    lastError = gateError;
                    break;
                }
                if (!slot) {
                    lastError = new ApiException(ErrorCode.UPSTREAM_ERROR, "上游通道繁忙，请稍后重试");
                    continue;
                }
                channelSlot = true;
                log.info(
                        "upstream request started",
                        StructuredArguments.kv("event", "upstream_request_started"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("requestId", requestId),
                        StructuredArguments.kv("channelId", channel.getId()),
                        StructuredArguments.kv("provider", channel.getProvider()),
                        StructuredArguments.kv("attempt", attemptNumber));
                UpstreamResponse upstream = null;
                try {
                    upstream = upstreamClient.send(
                            channel,
                            request.upstreamBody(),
                            request.stream(),
                            TraceContext.currentTraceId(),
                            requestId);
                } catch (IOException e) {
                    ChannelGuard.recordFailure(breaker, attemptStart, e);
                    breakerSettled = true;
                    metrics.upstreamDuration(channel.getId(), "failed", System.nanoTime() - attemptStart);
                    boolean timeout = e instanceof java.net.http.HttpTimeoutException;
                    lastError = timeout
                            ? new ApiException(ErrorCode.UPSTREAM_TIMEOUT)
                            : new ApiException(ErrorCode.UPSTREAM_ERROR, "上游模型服务暂时不可用");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ChannelGuard.recordFailure(breaker, attemptStart, e);
                    breakerSettled = true;
                    metrics.upstreamDuration(channel.getId(), "failed", System.nanoTime() - attemptStart);
                    lastError = new ApiException(ErrorCode.UPSTREAM_ERROR, "上游请求被中断");
                }
                if (upstream != null) {
                    int status = upstream.status();
                    lastUpstreamStatus = status;
                    if (isRetryableStatus(status)) {
                        ChannelGuard.recordFailure(
                                breaker, attemptStart, new IllegalStateException("upstream status " + status));
                        breakerSettled = true;
                        metrics.upstreamDuration(channel.getId(), "failed", System.nanoTime() - attemptStart);
                        int retryAfter = parseRetryAfter(upstream.header("Retry-After"));
                        upstream.closeQuietly();
                        lastError = status == 429
                                ? new ApiException(ErrorCode.RATE_LIMITED, "上游模型服务限流，请稍后重试").withRetryAfter(retryAfter)
                                : new ApiException(ErrorCode.UPSTREAM_ERROR, "上游模型服务暂时不可用");
                    } else if (status < 200 || status >= 300) {
                        ChannelGuard.recordSuccess(breaker, attemptStart);
                        breakerSettled = true;
                        metrics.upstreamDuration(channel.getId(), "failed", System.nanoTime() - attemptStart);
                        ApiException mapped = mapNonRetryableUpstreamError(status, upstream);
                        upstream.closeQuietly();
                        lastError = mapped;
                        break;
                    } else {
                        ChannelGuard.recordSuccess(breaker, attemptStart);
                        breakerSettled = true;
                        metrics.upstreamDuration(channel.getId(), "ok", System.nanoTime() - attemptStart);
                        recorder.markStreaming(requestId, channel.getId(), status);
                        if (request.stream()) {
                            return relayStream(
                                    requestId,
                                    principal,
                                    request,
                                    price,
                                    promptEstimate,
                                    channel,
                                    upstream,
                                    response,
                                    startedNanos);
                        }
                        return relayJson(
                                requestId, principal, request, price, promptEstimate, upstream, response, startedNanos);
                    }
                }
                if (attemptNumber < maxAttempts) {
                    log.warn(
                            "upstream retry",
                            StructuredArguments.kv("event", "upstream_retry"),
                            StructuredArguments.kv("outcome", "rejected"),
                            StructuredArguments.kv("requestId", requestId),
                            StructuredArguments.kv("channelId", channel.getId()),
                            StructuredArguments.kv("attempt", attemptNumber),
                            StructuredArguments.kv(
                                    "reason", lastError.errorCode().code()),
                            StructuredArguments.kv("waitMs", 0));
                    continue;
                }
                break;
            } finally {
                if (channelSlot) {
                    admissionGate.releaseChannel(channel.getId());
                }
                bulkhead.onComplete();
                if (!breakerSettled) {
                    breaker.releasePermission();
                }
            }
        }
        ApiException error =
                lastError != null ? lastError : new ApiException(ErrorCode.UPSTREAM_ERROR, "上游通道暂不可用，请稍后重试");
        int totalMs = elapsedMs(startedNanos);
        releaseFunds(
                requestId,
                principal.userId(),
                ChatRequestRecorder.STATUS_UPSTREAM_FAILED,
                error.errorCode().code(),
                lastUpstreamStatus,
                null,
                totalMs);
        metrics.requestCompleted(
                request.model(),
                ChatRequestRecorder.STATUS_UPSTREAM_FAILED,
                error.errorCode().code());
        log.warn(
                "chat request failed before output",
                StructuredArguments.kv("event", "chat_request_failed"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("stage", "upstream_select"),
                StructuredArguments.kv("errorCode", error.errorCode().code()),
                StructuredArguments.kv("upstreamStatus", lastUpstreamStatus));
        throw error;
    }

    private Integer relayJson(
            String requestId,
            AuthPrincipal principal,
            ParsedRequest request,
            PriceSnapshot price,
            long promptEstimate,
            UpstreamResponse upstream,
            HttpServletResponse response,
            long startedNanos)
            throws IOException {
        byte[] body;
        try {
            long bodyTimeoutMs =
                    (long) upstreamProperties.getFirstByteTimeoutMs() + upstreamProperties.getReadIdleTimeoutMs();
            body = upstream.readAllBounded(MAX_NONSTREAM_RESPONSE_BYTES, bodyTimeoutMs);
        } catch (IOException e) {
            int totalMs = elapsedMs(startedNanos);
            releaseFunds(
                    requestId,
                    principal.userId(),
                    ChatRequestRecorder.STATUS_UPSTREAM_FAILED,
                    ErrorCode.UPSTREAM_ERROR.code(),
                    upstream.status(),
                    null,
                    totalMs);
            metrics.requestCompleted(request.model(), ChatRequestRecorder.STATUS_UPSTREAM_FAILED, "UPSTREAM_ERROR");
            log.warn(
                    "chat upstream body read failed",
                    StructuredArguments.kv("event", "chat_request_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("requestId", requestId),
                    StructuredArguments.kv("errorCode", "UPSTREAM_ERROR"));
            throw new ApiException(ErrorCode.UPSTREAM_ERROR, "上游模型服务暂时不可用");
        }
        ResolvedUsage usage = resolveNonStreamUsage(body, promptEstimate);
        Micros cost = CostCalculator.cost(
                usage.promptTokens(), usage.completionTokens(), price.inputUnitPrice(), price.outputUnitPrice());
        int totalMs = elapsedMs(startedNanos);
        Integer tokensUsed = tokenTotal(usage.promptTokens(), usage.completionTokens());
        SettleOutcome settle = settleWithGuard(
                requestId,
                principal.userId(),
                usage,
                cost,
                ChatRequestRecorder.STATUS_COMPLETED,
                null,
                200,
                totalMs,
                totalMs);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("X-BookFriend-Request-Id", requestId);
        response.getOutputStream().write(body);
        response.flushBuffer();
        metrics.requestCompleted(request.model(), ChatRequestRecorder.STATUS_COMPLETED, settle.metricsError());
        log.info(
                "chat request completed",
                StructuredArguments.kv("event", "chat_request_completed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("promptTokens", usage.promptTokens()),
                StructuredArguments.kv("completionTokens", usage.completionTokens()),
                StructuredArguments.kv("usageSource", usage.usageSource()),
                StructuredArguments.kv("costMicros", cost.amount()),
                StructuredArguments.kv("totalMs", totalMs));
        return tokensUsed;
    }

    private Integer relayStream(
            String requestId,
            AuthPrincipal principal,
            ParsedRequest request,
            PriceSnapshot price,
            long promptEstimate,
            UpstreamChannelRow channel,
            UpstreamResponse upstream,
            HttpServletResponse response,
            long startedNanos)
            throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("X-BookFriend-Request-Id", requestId);
        ServletOutputStream out = response.getOutputStream();
        Long ttftNanos = null;
        Integer upstreamPrompt = null;
        Integer upstreamCompletion = null;
        boolean upstreamUsageSeen = false;
        boolean sawDone = false;
        boolean forwardedData = false;
        byte[] doneEvent = null;
        String terminalStatus = ChatRequestRecorder.STATUS_COMPLETED;
        String failureCode = null;
        CompletionEstimator completionEstimator = new CompletionEstimator();
        metrics.streamStarted(channel.getId());
        try (StreamMonitor monitor =
                new StreamMonitor(out, upstream.body(), startedNanos, gatewayProperties, upstreamProperties)) {
            monitor.start();
            SseEventReader reader = new SseEventReader(upstream.body());
            // MONEY-4: renew the hold expiry while the stream keeps producing output so the sweeper
            // never reclaims a long-running request mid-stream.
            long holdTtlSeconds = Math.max(1, gatewayProperties.getBilling().getHoldTtlSeconds());
            long renewIntervalNanos = TimeUnit.SECONDS.toNanos(Math.max(1L, holdTtlSeconds / 3));
            long lastRenewNanos = System.nanoTime();
            try {
                byte[] event;
                while ((event = reader.next()) != null) {
                    monitor.touchRead();
                    long loopNanos = System.nanoTime();
                    if (loopNanos - lastRenewNanos >= renewIntervalNanos) {
                        lastRenewNanos = loopNanos;
                        renewStreamHold(requestId, principal.userId(), holdTtlSeconds);
                    }
                    if (SseEventInspector.isDoneMarker(event)) {
                        doneEvent = event;
                        sawDone = true;
                        break;
                    }
                    SseEventInspector.UsageFrame usage = SseEventInspector.inspect(event, objectMapper);
                    if (usage != null) {
                        if (usage.promptTokens() != null) {
                            upstreamPrompt = usage.promptTokens();
                        }
                        if (usage.completionTokens() != null) {
                            upstreamCompletion = usage.completionTokens();
                        }
                        upstreamUsageSeen =
                                upstreamUsageSeen || usage.promptTokens() != null || usage.completionTokens() != null;
                        if (usage.usageOnly() && !request.clientWantsUsage()) {
                            continue;
                        }
                    }
                    monitor.write(event);
                    if (containsDataLine(event)) {
                        forwardedData = true;
                        if (ttftNanos == null) {
                            ttftNanos = System.nanoTime() - startedNanos;
                            metrics.ttft(request.model(), ttftNanos);
                            log.info(
                                    "upstream first token",
                                    StructuredArguments.kv("event", "upstream_first_token"),
                                    StructuredArguments.kv("outcome", "ok"),
                                    StructuredArguments.kv("requestId", requestId),
                                    StructuredArguments.kv("channelId", channel.getId()),
                                    StructuredArguments.kv("ttftMs", (int) (ttftNanos / 1_000_000)));
                        }
                        if (usage == null) {
                            accumulateCompletion(event, completionEstimator);
                        }
                    }
                }
            } catch (IOException streamError) {
                if (monitor.idleTimedOut() || monitor.maxDurationExceeded()) {
                    terminalStatus = ChatRequestRecorder.STATUS_TIMEOUT;
                    failureCode = ErrorCode.UPSTREAM_TIMEOUT.code();
                } else if (monitor.clientWriteFailed()) {
                    terminalStatus = ChatRequestRecorder.STATUS_CLIENT_CANCELLED;
                    failureCode = null;
                } else {
                    terminalStatus = ChatRequestRecorder.STATUS_UPSTREAM_FAILED;
                    failureCode = ErrorCode.UPSTREAM_ERROR.code();
                }
            }
            if (monitor.clientWriteFailed()) {
                terminalStatus = ChatRequestRecorder.STATUS_CLIENT_CANCELLED;
                failureCode = null;
            } else if (ChatRequestRecorder.STATUS_COMPLETED.equals(terminalStatus) && !sawDone) {
                terminalStatus = ChatRequestRecorder.STATUS_UPSTREAM_FAILED;
                failureCode = ErrorCode.UPSTREAM_ERROR.code();
            }
            int totalMs = elapsedMs(startedNanos);
            Integer ttftMs = ttftNanos == null ? null : (int) (ttftNanos / 1_000_000);
            boolean hasOutput = forwardedData || upstreamUsageSeen || completionEstimator.tokens() > 0;
            boolean shouldCharge = ChatRequestRecorder.STATUS_COMPLETED.equals(terminalStatus)
                    || ChatRequestRecorder.STATUS_TIMEOUT.equals(terminalStatus)
                    || hasOutput;
            Integer actualTokens = null;
            if (shouldCharge) {
                ResolvedUsage usage = resolveStreamUsage(
                        upstreamUsageSeen,
                        upstreamPrompt,
                        upstreamCompletion,
                        promptEstimate,
                        completionEstimator.tokens());
                Micros cost = CostCalculator.cost(
                        usage.promptTokens(),
                        usage.completionTokens(),
                        price.inputUnitPrice(),
                        price.outputUnitPrice());
                // MONEY-12: record the TPM-return count before settlement so a failed settlement still
                // returns the real token usage instead of null (which refunds the full reservation).
                actualTokens = tokenTotal(usage.promptTokens(), usage.completionTokens());
                SettleOutcome settle = settleWithGuard(
                        requestId, principal.userId(), usage, cost, terminalStatus, failureCode, 200, ttftMs, totalMs);
                if (ChatRequestRecorder.STATUS_COMPLETED.equals(terminalStatus)) {
                    metrics.requestCompleted(request.model(), terminalStatus, settle.metricsError());
                    log.info(
                            "chat request completed",
                            StructuredArguments.kv("event", "chat_request_completed"),
                            StructuredArguments.kv("outcome", "ok"),
                            StructuredArguments.kv("requestId", requestId),
                            StructuredArguments.kv("promptTokens", usage.promptTokens()),
                            StructuredArguments.kv("completionTokens", usage.completionTokens()),
                            StructuredArguments.kv("usageSource", usage.usageSource()),
                            StructuredArguments.kv("costMicros", cost.amount()),
                            StructuredArguments.kv("ttftMs", ttftMs),
                            StructuredArguments.kv("totalMs", totalMs));
                } else {
                    metrics.requestCompleted(request.model(), terminalStatus, failureCode);
                }
            } else {
                releaseFunds(requestId, principal.userId(), terminalStatus, failureCode, 200, ttftMs, totalMs);
                metrics.requestCompleted(request.model(), terminalStatus, failureCode);
            }
            if (ChatRequestRecorder.STATUS_COMPLETED.equals(terminalStatus)) {
                if (doneEvent != null && !monitor.clientWriteFailed()) {
                    try {
                        monitor.write(doneEvent);
                    } catch (IOException ignored) {
                        // client vanished after settlement; state is already consistent
                    }
                }
            } else if (ChatRequestRecorder.STATUS_CLIENT_CANCELLED.equals(terminalStatus)) {
                log.warn(
                        "stream client disconnected",
                        StructuredArguments.kv("event", "stream_client_disconnected"),
                        StructuredArguments.kv("outcome", "rejected"),
                        StructuredArguments.kv("requestId", requestId),
                        StructuredArguments.kv("elapsedMs", totalMs));
            } else if (!monitor.clientWriteFailed()) {
                ErrorCode errorCode = ChatRequestRecorder.STATUS_TIMEOUT.equals(terminalStatus)
                        ? ErrorCode.UPSTREAM_TIMEOUT
                        : ErrorCode.UPSTREAM_ERROR;
                writeSseError(monitor, errorCode);
                log.warn(
                        ChatRequestRecorder.STATUS_TIMEOUT.equals(terminalStatus)
                                ? "stream timed out"
                                : "stream failed mid-flight",
                        StructuredArguments.kv(
                                "event",
                                ChatRequestRecorder.STATUS_TIMEOUT.equals(terminalStatus)
                                        ? "stream_timeout"
                                        : "chat_request_failed"),
                        StructuredArguments.kv("outcome", "failed"),
                        StructuredArguments.kv("requestId", requestId),
                        StructuredArguments.kv("stage", "stream"),
                        StructuredArguments.kv("errorCode", errorCode.code()),
                        StructuredArguments.kv("elapsedMs", totalMs));
            }
            return actualTokens;
        } finally {
            metrics.streamFinished(channel.getId());
        }
    }

    /** MONEY-4: best-effort hold heartbeat; a failed renewal must never break the stream. */
    private void renewStreamHold(String requestId, long userId, long holdTtlSeconds) {
        try {
            billingService.renewHold(userId, requestId, clock.instant().plusSeconds(holdTtlSeconds));
        } catch (RuntimeException e) {
            log.warn(
                    "stream hold renewal failed",
                    StructuredArguments.kv("event", "hold_renew_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("requestId", requestId),
                    e);
        }
    }

    /** MONEY-12: overflows clamp to {@link Integer#MAX_VALUE} instead of wrapping negative. */
    private static int tokenTotal(long promptTokens, long completionTokens) {
        long total = Math.max(0L, promptTokens) + Math.max(0L, completionTokens);
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /**
     * MONEY-12: returns an explicit outcome so callers and metrics distinguish an idempotent replay
     * of an already-settled request from usage that arrived after the hold expired (unsettled, a
     * reconciliation diff is recorded) and from a genuine settlement failure.
     */
    private SettleOutcome settleWithGuard(
            String requestId,
            long userId,
            ResolvedUsage usage,
            Micros cost,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs) {
        try {
            ChatBillingService.SettlementOutcome outcome = billingService.settleAndRecord(
                    requestId,
                    userId,
                    usage.promptTokens(),
                    usage.completionTokens(),
                    usage.usageSource(),
                    status,
                    errorCode,
                    upstreamStatus,
                    ttftMs,
                    totalMs,
                    cost);
            if (outcome.charged()) {
                return SettleOutcome.CHARGED;
            }
            return outcome.late() ? SettleOutcome.LATE : SettleOutcome.REPLAYED;
        } catch (SettleInvariantViolationException e) {
            handleSettleViolation(requestId, userId, cost, e);
            return SettleOutcome.FAILED;
        } catch (org.springframework.dao.DataAccessException e) {
            handleSettlementPersistenceFailure(
                    requestId, userId, usage, cost, status, errorCode, upstreamStatus, ttftMs, totalMs, e);
            return SettleOutcome.FAILED;
        }
    }

    /** Explicit settlement outcome; {@link #metricsError()} maps it onto the completion error label. */
    enum SettleOutcome {
        CHARGED,
        REPLAYED,
        LATE,
        FAILED;

        String metricsError() {
            return switch (this) {
                case CHARGED, REPLAYED -> null;
                case LATE -> "SETTLE_LATE";
                case FAILED -> "SETTLE_FAILED";
            };
        }
    }

    private void handleSettlementPersistenceFailure(
            String requestId,
            long userId,
            ResolvedUsage usage,
            Micros cost,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs,
            org.springframework.dao.DataAccessException error) {
        log.error(
                "settlement persistence failed; enqueueing SETTLEMENT_RETRY outbox event",
                StructuredArguments.kv("event", "settlement_retry_enqueued"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("costMicros", cost.amount()),
                error);
        try {
            billingService.enqueueSettlementRetry(
                    requestId,
                    userId,
                    usage.promptTokens(),
                    usage.completionTokens(),
                    usage.usageSource(),
                    status,
                    errorCode,
                    upstreamStatus,
                    ttftMs,
                    totalMs,
                    cost.amount());
        } catch (RuntimeException enqueueError) {
            log.error(
                    "failed to enqueue SETTLEMENT_RETRY; hold will be reclaimed by sweeper",
                    StructuredArguments.kv("event", "settlement_retry_enqueue_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("requestId", requestId),
                    enqueueError);
        }
    }

    private void releaseFunds(
            String requestId,
            long userId,
            String status,
            String errorCode,
            Integer upstreamStatus,
            Integer ttftMs,
            int totalMs) {
        try {
            billingService.releaseAndRecord(requestId, userId, status, errorCode, upstreamStatus, ttftMs, totalMs);
        } catch (SettleInvariantViolationException e) {
            handleSettleViolation(requestId, userId, Micros.ZERO, e);
        } catch (org.springframework.dao.DataAccessException e) {
            // MONEY-NEW-1: a transient DB failure while releasing must not bubble up as a 500 after
            // the SSE response has started; the request row stays ADMITTED and the sweeper's
            // expireOverdueHolds reclaims the hold once its TTL passes.
            log.error(
                    "failed to release hold and record request; sweeper will reclaim",
                    StructuredArguments.kv("event", "release_fund_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("requestId", requestId),
                    StructuredArguments.kv("userId", userId),
                    e);
        }
    }

    private void handleSettleViolation(
            String requestId, long userId, Micros cost, SettleInvariantViolationException e) {
        metrics.settleInvariantViolation();
        log.error(
                "wallet invariant violated during settlement",
                StructuredArguments.kv("event", "settle_invariant_violation"),
                StructuredArguments.kv("outcome", "failed"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("expected", cost.amount()),
                StructuredArguments.kv("detail", e.getMessage()));
        try {
            usageDiffRecorder.recordSettleInvariantViolation(requestId, userId, cost.amount(), e.getMessage());
        } catch (RuntimeException diffError) {
            log.error(
                    "failed to record settlement invariant diff",
                    StructuredArguments.kv("event", "recon_diff_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("requestId", requestId),
                    diffError);
        }
        try {
            recorder.markSettleFailed(requestId, "SETTLE_FAILED");
        } catch (RuntimeException updateError) {
            log.error(
                    "failed to mark request settle failure",
                    StructuredArguments.kv("event", "chat_request_update_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("requestId", requestId),
                    updateError);
        }
    }

    private void accumulateCompletion(byte[] event, CompletionEstimator estimator) {
        if (!containsBytes(event, CONTENT_MARKER) && !containsBytes(event, ARGUMENTS_MARKER)) {
            return;
        }
        String payload = dataPayload(event);
        if (payload.isEmpty() || "[DONE]".equals(payload)) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            if (root == null) {
                return;
            }
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray()) {
                return;
            }
            for (JsonNode choice : choices) {
                JsonNode delta = choice.get("delta");
                if (delta == null || !delta.isObject()) {
                    continue;
                }
                JsonNode content = delta.get("content");
                if (content != null && content.isTextual()) {
                    estimator.add(content.asText());
                }
                JsonNode toolCalls = delta.get("tool_calls");
                if (toolCalls != null && toolCalls.isArray()) {
                    for (JsonNode call : toolCalls) {
                        JsonNode function = call.get("function");
                        if (function != null) {
                            JsonNode arguments = function.get("arguments");
                            if (arguments != null && arguments.isTextual()) {
                                estimator.add(arguments.asText());
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            // malformed upstream event: bytes were already forwarded verbatim; estimation skips it
        }
    }

    /** Joins the {@code data:} payload lines of one raw SSE event (comment lines are ignored). */
    private static String dataPayload(byte[] event) {
        String text = new String(event, StandardCharsets.UTF_8);
        StringBuilder payload = new StringBuilder();
        for (String line : text.split("\r\n|\r|\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            if (payload.length() > 0) {
                payload.append('\n');
            }
            payload.append(line.substring("data:".length()).trim());
        }
        return payload.toString();
    }

    private ResolvedUsage resolveNonStreamUsage(byte[] body, long promptEstimate) {
        Integer upstreamPrompt = null;
        Integer upstreamCompletion = null;
        CompletionEstimator estimator = new CompletionEstimator();
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root != null) {
                JsonNode usage = root.get("usage");
                if (usage != null && usage.isObject()) {
                    JsonNode prompt =
                            usage.has("prompt_tokens") ? usage.get("prompt_tokens") : usage.get("input_tokens");
                    JsonNode completion = usage.has("completion_tokens")
                            ? usage.get("completion_tokens")
                            : usage.get("output_tokens");
                    upstreamPrompt = SseEventInspector.parseTokenCount(prompt);
                    upstreamCompletion = SseEventInspector.parseTokenCount(completion);
                }
                JsonNode choices = root.get("choices");
                if (choices != null && choices.isArray() && !choices.isEmpty()) {
                    JsonNode message = choices.get(0).get("message");
                    if (message != null && message.isObject()) {
                        JsonNode content = message.get("content");
                        if (content != null && content.isTextual()) {
                            estimator.add(content.asText());
                        }
                        JsonNode toolCalls = message.get("tool_calls");
                        if (toolCalls != null && toolCalls.isArray()) {
                            for (JsonNode call : toolCalls) {
                                JsonNode arguments = call.path("function").get("arguments");
                                if (arguments != null && arguments.isTextual()) {
                                    estimator.add(arguments.asText());
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            // non-JSON upstream body: fall through to estimation with zero completion tokens
        }
        return combineUsage(upstreamPrompt, upstreamCompletion, promptEstimate, estimator.tokens());
    }

    private ResolvedUsage resolveStreamUsage(
            boolean upstreamUsageSeen,
            Integer upstreamPrompt,
            Integer upstreamCompletion,
            long promptEstimate,
            long completionEstimate) {
        if (!upstreamUsageSeen) {
            return new ResolvedUsage(promptEstimate, completionEstimate, ChatRequestRecorder.USAGE_SOURCE_ESTIMATED);
        }
        return combineUsage(upstreamPrompt, upstreamCompletion, promptEstimate, completionEstimate);
    }

    private ResolvedUsage combineUsage(
            Integer upstreamPrompt, Integer upstreamCompletion, long promptEstimate, long completionEstimate) {
        if (upstreamPrompt != null && upstreamCompletion != null) {
            return new ResolvedUsage(upstreamPrompt, upstreamCompletion, ChatRequestRecorder.USAGE_SOURCE_UPSTREAM);
        }
        long prompt = upstreamPrompt != null ? upstreamPrompt : promptEstimate;
        long completion = upstreamCompletion != null ? upstreamCompletion : completionEstimate;
        return new ResolvedUsage(prompt, completion, ChatRequestRecorder.USAGE_SOURCE_ESTIMATED);
    }

    private void writeSseError(StreamMonitor monitor, ErrorCode errorCode) {
        try {
            byte[] payload = objectMapper.writeValueAsBytes(OpenAiErrorResponse.of(errorCode, null));
            byte[] frame =
                    ("data: " + new String(payload, StandardCharsets.UTF_8) + "\n\n").getBytes(StandardCharsets.UTF_8);
            monitor.write(frame);
        } catch (IOException ignored) {
            // client already gone
        }
    }

    private ApiException mapNonRetryableUpstreamError(int status, UpstreamResponse upstream) {
        byte[] body;
        try {
            long bodyTimeoutMs =
                    (long) upstreamProperties.getFirstByteTimeoutMs() + upstreamProperties.getReadIdleTimeoutMs();
            body = upstream.readAllBounded(MAX_UPSTREAM_ERROR_BYTES, bodyTimeoutMs);
        } catch (IOException e) {
            body = new byte[0];
        }
        String text = new String(body, StandardCharsets.UTF_8);
        String message = extractErrorMessage(text);
        String lower = text.toLowerCase(Locale.ROOT);
        if (status == 400) {
            if (lower.contains("context_length_exceeded")
                    || lower.contains("context window")
                    || lower.contains("maximum context length")) {
                return new ApiException(
                        ErrorCode.CONTEXT_WINDOW_EXCEEDED,
                        message == null ? ErrorCode.CONTEXT_WINDOW_EXCEEDED.defaultMessage() : message);
            }
            return new ApiException(
                    ErrorCode.INVALID_REQUEST,
                    message == null ? ErrorCode.INVALID_REQUEST.defaultMessage() : truncate(message));
        }
        if (status == 404) {
            return new ApiException(ErrorCode.MODEL_NOT_FOUND, message == null ? "模型不存在" : truncate(message));
        }
        if (status == 413) {
            return new ApiException(ErrorCode.PAYLOAD_TOO_LARGE);
        }
        return new ApiException(ErrorCode.UPSTREAM_ERROR, "上游模型服务暂时不可用");
    }

    /** Header value is a bounded label; anything outside {@code [A-Za-z0-9_-]{1,64}} is ignored. */
    static String sanitizeClientFeature(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.matches("[A-Za-z0-9_-]{1,64}") ? trimmed : null;
    }

    private static long effectiveMaxOutputTokens(ModelSpec spec, Integer requestedMaxTokens) {
        if (requestedMaxTokens == null) {
            return spec.maxOutputTokens();
        }
        return Math.min(requestedMaxTokens.longValue(), spec.maxOutputTokens());
    }

    private static ModelSpec resolveModelSpec(List<ChannelBinding> candidates, String modelId) {
        for (ChannelBinding binding : candidates) {
            for (ModelSpec spec : binding.models()) {
                if (spec.id().equals(modelId)) {
                    return spec;
                }
            }
        }
        throw new ApiException(ErrorCode.MODEL_NOT_FOUND, "模型不存在");
    }

    private ParsedRequest parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体不能为空");
        }
        ObjectNode root;
        try {
            JsonNode node = objectMapper.readTree(rawBody);
            if (!(node instanceof ObjectNode objectNode)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体必须为 JSON 对象");
            }
            root = objectNode;
        } catch (IOException e) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体不是合法 JSON");
        }
        JsonNode modelNode = root.get("model");
        if (modelNode == null || !modelNode.isTextual() || modelNode.asText().isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "model 不能为空");
        }
        String model = modelNode.asText().trim();
        if (model.length() > MAX_MODEL_LENGTH) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "model 过长");
        }
        JsonNode messagesNode = root.get("messages");
        if (messagesNode == null || !messagesNode.isArray() || messagesNode.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "messages 必须是非空数组");
        }
        JsonNode streamNode = root.get("stream");
        if (streamNode != null && !streamNode.isBoolean() && !streamNode.isNull()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "stream 必须为布尔值");
        }
        boolean stream = streamNode != null && streamNode.asBoolean(false);
        Integer maxTokens = parseMaxTokens(root);
        boolean clientWantsUsage =
                stream && root.path("stream_options").path("include_usage").asBoolean(false);
        byte[] upstreamBody = rawBody;
        if (stream && !clientWantsUsage) {
            ObjectNode copy = root.deepCopy();
            JsonNode options = copy.get("stream_options");
            ObjectNode optionsObject =
                    options instanceof ObjectNode existing ? existing : copy.putObject("stream_options");
            optionsObject.put("include_usage", true);
            try {
                upstreamBody = objectMapper.writeValueAsBytes(copy);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "请求体无法序列化");
            }
        }
        return new ParsedRequest(model, stream, clientWantsUsage, upstreamBody, root, maxTokens);
    }

    private static Integer parseMaxTokens(ObjectNode root) {
        for (String field : new String[] {"max_completion_tokens", "max_tokens"}) {
            JsonNode node = root.get(field);
            if (node == null || node.isNull()) {
                continue;
            }
            if (!node.isIntegralNumber() || !node.canConvertToLong()) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, field + " 必须为正整数");
            }
            long value = node.asLong();
            if (value <= 0 || value > 100_000_000L) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, field + " 超出允许范围");
            }
            return (int) value;
        }
        return null;
    }

    private String extractErrorMessage(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            JsonNode error = node == null ? null : node.get("error");
            String message = error != null && error.hasNonNull("message")
                    ? error.get("message").asText()
                    : node != null && node.hasNonNull("message")
                            ? node.get("message").asText()
                            : null;
            if (message == null || message.isBlank()) {
                return null;
            }
            return truncate(message);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    private static String truncate(String value) {
        return value.length() <= MAX_ERROR_MESSAGE_LENGTH ? value : value.substring(0, MAX_ERROR_MESSAGE_LENGTH);
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500;
    }

    private static int parseRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return 1;
        }
        try {
            long seconds = Long.parseLong(header.trim());
            return (int) Math.max(1, Math.min(60, seconds));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static int elapsedMs(long startedNanos) {
        return (int) ((System.nanoTime() - startedNanos) / 1_000_000L);
    }

    /** True when the raw SSE event contains a non-comment {@code data:} line. */
    private static boolean containsDataLine(byte[] raw) {
        int index = 0;
        while (index < raw.length) {
            while (index < raw.length && (raw[index] == '\r' || raw[index] == '\n')) {
                index++;
            }
            int lineStart = index;
            while (index < raw.length && raw[index] != '\n' && raw[index] != '\r') {
                index++;
            }
            int length = index - lineStart;
            if (length == 0) {
                continue;
            }
            if (raw[lineStart] == ':') {
                continue;
            }
            return length >= 5
                    && raw[lineStart] == 'd'
                    && raw[lineStart + 1] == 'a'
                    && raw[lineStart + 2] == 't'
                    && raw[lineStart + 3] == 'a'
                    && raw[lineStart + 4] == ':';
        }
        return false;
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private record ParsedRequest(
            String model,
            boolean stream,
            boolean clientWantsUsage,
            byte[] upstreamBody,
            ObjectNode root,
            Integer maxTokens) {}

    private record ResolvedUsage(long promptTokens, long completionTokens, String usageSource) {}

    /**
     * Watches one SSE response: forwards raw bytes under a {@link ReentrantLock} (no carrier pinning
     * on virtual threads), emits keep-alive comments on idle write periods, and closes the upstream
     * stream on read-idle or max-duration breaches.
     */
    private static final class StreamMonitor implements AutoCloseable {

        private final ServletOutputStream out;
        private final InputStream upstreamBody;
        private final long startedNanos;
        private final long heartbeatNanos;
        private final long readIdleNanos;
        private final long maxDurationNanos;
        private final ReentrantLock writeLock = new ReentrantLock();
        private volatile long lastWriteNanos;
        private volatile long lastReadNanos;
        private volatile boolean finished;
        private volatile boolean idleTimedOut;
        private volatile boolean maxDurationExceeded;
        private volatile boolean clientWriteFailed;
        private ScheduledFuture<?> task;

        StreamMonitor(
                ServletOutputStream out,
                InputStream upstreamBody,
                long startedNanos,
                GatewayProperties props,
                UpstreamProperties upstreamProps) {
            this.out = out;
            this.upstreamBody = upstreamBody;
            this.startedNanos = startedNanos;
            this.heartbeatNanos = TimeUnit.SECONDS.toNanos(props.getStream().getHeartbeatIntervalSeconds());
            this.readIdleNanos = TimeUnit.MILLISECONDS.toNanos(upstreamProps.getReadIdleTimeoutMs());
            this.maxDurationNanos = TimeUnit.SECONDS.toNanos(props.getStream().getMaxDurationSeconds());
            long now = System.nanoTime();
            this.lastWriteNanos = now;
            this.lastReadNanos = now;
        }

        void start() {
            task = WATCHDOG_SCHEDULER.scheduleAtFixedRate(this::tick, 200, 200, TimeUnit.MILLISECONDS);
        }

        void touchRead() {
            lastReadNanos = System.nanoTime();
        }

        void write(byte[] event) throws IOException {
            writeLock.lock();
            try {
                out.write(event);
                out.flush();
                lastWriteNanos = System.nanoTime();
            } catch (IOException e) {
                // MONEY-5: any write failure means the client is gone; flag it before rethrowing so
                // the terminal status is CLIENT_CANCELLED rather than UPSTREAM_FAILED.
                clientWriteFailed = true;
                throw e;
            } finally {
                writeLock.unlock();
            }
        }

        boolean idleTimedOut() {
            return idleTimedOut;
        }

        boolean maxDurationExceeded() {
            return maxDurationExceeded;
        }

        boolean clientWriteFailed() {
            return clientWriteFailed;
        }

        private void tick() {
            if (finished) {
                return;
            }
            long now = System.nanoTime();
            if (now - startedNanos > maxDurationNanos) {
                maxDurationExceeded = true;
                closeUpstream();
                return;
            }
            if (now - lastReadNanos > readIdleNanos) {
                idleTimedOut = true;
                closeUpstream();
                return;
            }
            if (now - lastWriteNanos >= heartbeatNanos) {
                if (!writeLock.tryLock()) {
                    return;
                }
                try {
                    if (finished || System.nanoTime() - lastWriteNanos < heartbeatNanos) {
                        return;
                    }
                    out.write(HEARTBEAT_EVENT);
                    out.flush();
                    lastWriteNanos = System.nanoTime();
                } catch (IOException e) {
                    clientWriteFailed = true;
                    closeUpstream();
                } finally {
                    writeLock.unlock();
                }
            }
        }

        private void closeUpstream() {
            try {
                upstreamBody.close();
            } catch (IOException ignored) {
                // already closed
            }
        }

        @Override
        public void close() {
            finished = true;
            if (task != null) {
                task.cancel(false);
            }
            closeUpstream();
        }
    }
}
