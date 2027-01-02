package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.SupportAssistantProperties;
import com.bookfriend.gateway.support.assistant.AssistantContext;
import com.bookfriend.gateway.support.assistant.AssistantDraft;
import com.bookfriend.gateway.support.assistant.AssistantStatus;
import com.bookfriend.gateway.support.assistant.LlmTicketAssistant;
import com.bookfriend.gateway.support.assistant.SupportAssistantGuard;
import com.bookfriend.gateway.support.assistant.TemplateTicketAssistant;
import com.bookfriend.gateway.support.mapper.AssistantRunMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.AssistantRunRow;
import com.bookfriend.gateway.support.model.SupportTicketMessageRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import com.bookfriend.gateway.support.service.SupportEvidenceService.EvidencePack;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Ops-only ticket assistant orchestration. Tries the LLM provider when configured; on any failure
 * (timeout, HTTP error, malformed JSON, schema violation, disallowed action) falls back to the
 * deterministic template and records the run as FALLBACK. Every generation is persisted in
 * {@code assistant_runs} with the evidence refs it saw; a draft only reaches the reader when an
 * operator adopts it through the normal reply endpoint (which then links the run id).
 */
@Service
public class SupportAssistantService {

    private static final Logger log = LoggerFactory.getLogger(SupportAssistantService.class);
    public static final String KIND_SUMMARY = "SUMMARY";
    public static final String KIND_DRAFT = "DRAFT";
    public static final String KIND_ACTIONS = "ACTIONS";
    public static final Set<String> KINDS = Set.of(KIND_SUMMARY, KIND_DRAFT, KIND_ACTIONS);
    private static final int DEFAULT_RUN_LIMIT = 10;
    private static final int MAX_RUN_LIMIT = 30;

    private final SupportTicketMapper ticketMapper;
    private final SupportEvidenceService evidenceService;
    private final TemplateTicketAssistant templateAssistant;
    private final LlmTicketAssistant llmAssistant;
    private final SupportAssistantGuard guard;
    private final SupportAssistantProperties properties;
    private final AssistantRunMapper runMapper;
    private final ObjectMapper objectMapper;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public SupportAssistantService(
            SupportTicketMapper ticketMapper,
            SupportEvidenceService evidenceService,
            TemplateTicketAssistant templateAssistant,
            LlmTicketAssistant llmAssistant,
            SupportAssistantGuard guard,
            SupportAssistantProperties properties,
            AssistantRunMapper runMapper,
            ObjectMapper objectMapper,
            GatewayMetrics metrics,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.evidenceService = evidenceService;
        this.templateAssistant = templateAssistant;
        this.llmAssistant = llmAssistant;
        this.guard = guard;
        this.properties = properties;
        this.runMapper = runMapper;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** SUP-15: fail at startup instead of silently treating an unknown provider value as auto. */
    @jakarta.annotation.PostConstruct
    void validateProvider() {
        String configured = normalizedProvider();
        if (!"auto".equals(configured) && !"template".equals(configured) && !"llm".equals(configured)) {
            throw new IllegalStateException("bf.gateway.support.assistant.provider must be auto, template or llm; got: "
                    + properties.getProvider());
        }
    }

    private String normalizedProvider() {
        return properties.getProvider() == null
                ? "auto"
                : properties.getProvider().trim().toLowerCase(Locale.ROOT);
    }

    public AssistantStatus status() {
        boolean llmConfigured = llmAssistant.configured();
        String configured = normalizedProvider();
        boolean templateOnly = "template".equals(configured) || ("auto".equals(configured) && !llmConfigured);
        // SUP-15: explicit llm without credentials stays visible as provider=llm + degraded=true.
        boolean llmUnavailable = "llm".equals(configured) && !llmConfigured;
        return new AssistantStatus(
                templateOnly ? "template" : "llm",
                llmConfigured,
                llmUnavailable,
                llmConfigured ? properties.getModel() : null,
                llmUnavailable
                        ? "已配置 llm 但缺少 base-url/api-key，已回退确定性模板"
                        : (llmConfigured ? null : "未配置模型，已使用确定性模板（template provider）"));
    }

    @AuditLog(action = "ASSISTANT_GENERATED", targetType = "TICKET", targetId = "#p1")
    public AssistantResult generate(long operatorId, String ticketNo, String rawKind) {
        String kind = rawKind == null ? "" : rawKind.trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "助手类型需为 SUMMARY / DRAFT / ACTIONS");
        }
        // SUP-13: per-operator rate limit applies before any database or LLM work.
        guard.checkRateLimit(operatorId);
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (ticket.getAssignedOpsId() != null && ticket.getAssignedOpsId().longValue() != operatorId) {
            throw new ApiException(ErrorCode.CONFLICT, "该工单已由其他工作人员受理，不能代为操作");
        }
        if (SupportTicketService.STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案，无需再生成助手建议");
        }

        long startedNanos = System.nanoTime();
        // SUP-13: cache key includes the ticket revision so a new message or status change
        // invalidates the cached result; repeated clicks reuse it instead of re-calling the LLM.
        String cacheKey = ticket.getId() + ":" + kind + ":"
                + (ticket.getUpdatedAt() == null ? 0L : ticket.getUpdatedAt().toEpochMilli());
        SupportAssistantGuard.Cached hit = guard.getCached(cacheKey);
        String provider;
        String model;
        boolean degraded;
        String status;
        AssistantDraft draft;
        List<String> evidenceRefs;
        if (hit != null) {
            provider = hit.provider();
            model = hit.model();
            degraded = hit.degraded();
            status = hit.status();
            draft = hit.draft();
            evidenceRefs = hit.evidenceRefs();
        } else {
            EvidencePack pack = evidenceService.build(ticket);
            List<String> thread = new ArrayList<>();
            for (SupportTicketMessageRow message : ticketMapper.listMessages(ticket.getId())) {
                thread.add(("OPS".equals(message.getAuthorRole()) ? "工作人员：" : "读者：") + message.getBody());
            }
            AssistantContext context = new AssistantContext(
                    ticket.getTicketNo(),
                    ticket.getCategory(),
                    ticket.getPriority(),
                    ticket.getStatus(),
                    ticket.getSubject(),
                    ticket.getRequestId(),
                    ticket.getOrderNo(),
                    ticket.getResolution(),
                    thread,
                    pack);
            evidenceRefs = pack.evidenceRefs();

            provider = "TEMPLATE";
            model = null;
            // SUP-15: degraded means "the LLM was intended but could not be used"; a deliberately
            // configured template provider is a normal OK run, not a degraded one.
            degraded = false;
            status = "OK";
            draft = null;
            String configured = normalizedProvider();
            boolean useLlm = !"template".equals(configured) && llmAssistant.configured();
            if (useLlm) {
                if (!guard.llmAllowed()) {
                    // SUP-13: circuit open — skip the failing provider and degrade immediately.
                    status = "FALLBACK";
                    degraded = true;
                    log.warn(
                            "assistant llm circuit open; using template",
                            StructuredArguments.kv("event", "support_assistant_circuit_open"),
                            StructuredArguments.kv("outcome", "degraded"),
                            StructuredArguments.kv("ticketNo", ticketNo),
                            StructuredArguments.kv("kind", kind));
                } else {
                    try {
                        draft = llmAssistant.generate(kind, context);
                        provider = "LLM";
                        model = properties.getModel();
                        guard.recordLlmSuccess();
                    } catch (RuntimeException e) {
                        status = "FALLBACK";
                        degraded = true;
                        guard.recordLlmFailure();
                        log.warn(
                                "assistant llm failed; falling back to template",
                                StructuredArguments.kv("event", "support_assistant_fallback"),
                                StructuredArguments.kv("outcome", "degraded"),
                                StructuredArguments.kv("ticketNo", ticketNo),
                                StructuredArguments.kv("kind", kind),
                                StructuredArguments.kv("reason", e.getMessage()));
                    }
                }
            } else if ("llm".equals(configured)) {
                status = "FALLBACK";
                degraded = true;
            }
            if (draft == null) {
                draft = templateAssistant.generate(kind, context);
            }
            if ("OK".equals(status)) {
                guard.putCached(cacheKey, provider, model, degraded, status, draft, evidenceRefs);
            }
        }
        int latencyMs = (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - startedNanos) / 1_000_000L);
        Instant now = clock.instant();
        AssistantRunRow run = new AssistantRunRow();
        run.setTicketId(ticket.getId());
        run.setKind(kind);
        run.setProvider(provider);
        run.setModel(model);
        run.setDegraded(degraded);
        run.setStatus(status);
        run.setLatencyMs(latencyMs);
        run.setCreatedBy(operatorId);
        run.setCreatedAt(now);
        try {
            run.setEvidenceRefs(objectMapper.writeValueAsString(evidenceRefs));
            run.setOutputJson(objectMapper.writeValueAsString(draft));
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize assistant output", e);
        }
        runMapper.insert(run);
        metrics.supportAssistant(provider, status);
        log.info(
                "support assistant run",
                StructuredArguments.kv("event", "support_assistant_run"),
                StructuredArguments.kv("outcome", status.toLowerCase(Locale.ROOT)),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("kind", kind),
                StructuredArguments.kv("provider", provider),
                StructuredArguments.kv("runId", run.getId()),
                StructuredArguments.kv("latencyMs", latencyMs),
                StructuredArguments.kv("cached", hit != null));
        return new AssistantResult(
                run.getId(),
                kind,
                provider,
                model,
                degraded,
                status,
                draft.text(),
                draft.actions(),
                evidenceRefs,
                latencyMs,
                now);
    }

    public List<AssistantRunView> runs(String ticketNo, Integer limit) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        int size = limit == null || limit <= 0 ? DEFAULT_RUN_LIMIT : Math.min(limit, MAX_RUN_LIMIT);
        return runMapper.listByTicket(ticket.getId(), size).stream()
                .map(row -> new AssistantRunView(
                        row.getId(),
                        row.getKind(),
                        row.getProvider(),
                        row.getModel(),
                        Boolean.TRUE.equals(row.getDegraded()),
                        row.getStatus(),
                        row.getLatencyMs(),
                        row.getOutputJson(),
                        row.getCreatedAt()))
                .toList();
    }

    /** One generation result returned to the ops console (never auto-sent). */
    public record AssistantResult(
            long runId,
            String kind,
            String provider,
            String model,
            boolean degraded,
            String status,
            String text,
            List<String> actions,
            List<String> evidenceRefs,
            int latencyMs,
            Instant createdAt) {}

    /** History row for the ops console. */
    public record AssistantRunView(
            long id,
            String kind,
            String provider,
            String model,
            boolean degraded,
            String status,
            Integer latencyMs,
            String outputJson,
            Instant createdAt) {}
}
