package com.bookfriend.gateway.gateway.upstream;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.crypto.Keyring;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.service.ChannelCatalog;
import com.bookfriend.gateway.gateway.upstream.mapper.UpstreamChannelMapper;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.bookfriend.gateway.port.OpsScopeGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ops channel management: create, read (API key masked to last 4 chars only) and update including
 * key rotation. Base URLs are restricted to the configured host allowlist (SSRF guard); plaintext
 * and ciphertext keys are never returned, logged or audited.
 */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsChannelService {

    private static final Logger log = LoggerFactory.getLogger(OpsChannelService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_DISABLED = "DISABLED";
    private static final int API_KEY_MAX = 512;

    private final UpstreamChannelMapper channelMapper;
    private final Keyring keyring;
    private final ObjectMapper objectMapper;
    private final GatewayProperties properties;
    private final ChannelGuard channelGuard;
    private final ChannelCatalog channelCatalog;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public OpsChannelService(
            UpstreamChannelMapper channelMapper,
            Keyring keyring,
            ObjectMapper objectMapper,
            GatewayProperties properties,
            ChannelGuard channelGuard,
            ChannelCatalog channelCatalog,
            OpsScopeGuard opsScope,
            Clock clock) {
        this.channelMapper = channelMapper;
        this.keyring = keyring;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.channelGuard = channelGuard;
        this.channelCatalog = channelCatalog;
        this.opsScope = opsScope;
        this.clock = clock;
    }

    /** Read-only channel health rows for the ops overview (status, weight, concurrency, breaker state). */
    public List<ChannelHealthView> health() {
        List<ChannelHealthView> views = new ArrayList<>();
        for (UpstreamChannelRow row : channelMapper.selectAll()) {
            views.add(new ChannelHealthView(
                    row.getId(),
                    row.getProvider(),
                    row.getBaseUrl(),
                    row.getStatus(),
                    row.getWeight(),
                    row.getMaxConcurrency(),
                    channelGuard.breakerState(row.getId())));
        }
        return views;
    }

    /** OPS-20: read-only health snapshot for one channel (status, weight, breaker state). */
    public ChannelHealthView healthOf(long channelId) {
        UpstreamChannelRow row = requireChannel(channelId);
        return new ChannelHealthView(
                row.getId(),
                row.getProvider(),
                row.getBaseUrl(),
                row.getStatus(),
                row.getWeight(),
                row.getMaxConcurrency(),
                channelGuard.breakerState(row.getId()));
    }

    /** Read-only projection consumed by the ops overview. */
    public record ChannelHealthView(
            Long id,
            String provider,
            String baseUrl,
            String status,
            int weight,
            int maxConcurrency,
            String circuitState) {}

    public List<ChannelView> list() {
        List<ChannelView> views = new ArrayList<>();
        for (UpstreamChannelRow row : channelMapper.selectAll()) {
            views.add(view(row));
        }
        return views;
    }

    public ChannelView get(long id) {
        return view(requireChannel(id));
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(
            action = "CHANNEL_CREATE",
            targetType = "UPSTREAM_CHANNEL",
            targetId = "#result != null ? #result.id() : #p1.provider()",
            before = "#p1")
    public ChannelView create(long operatorId, @Valid CreateChannelRequest request) {
        opsScope.requireAny("ADMIN");
        String provider = requireProvider(request.provider());
        String baseUrl = validateBaseUrl(request.baseUrl());
        String apiKey = requireApiKey(request.apiKey());
        String modelsJson = validateModels(request.models());
        int weight = request.weight() == null ? 100 : request.weight();
        int maxConcurrency = request.maxConcurrency() == null ? 100 : request.maxConcurrency();
        if (weight < 1) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "weight 必须大于 0");
        }
        if (maxConcurrency < 1) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "maxConcurrency 必须大于 0");
        }
        Instant now = clock.instant();
        Keyring.EncryptedSecret secret = keyring.encrypt(apiKey);
        UpstreamChannelRow row = new UpstreamChannelRow();
        row.setProvider(provider);
        row.setBaseUrl(baseUrl);
        row.setApiKeyCiphertext(secret.ciphertext());
        row.setApiKeyKid(secret.kid());
        row.setApiKeyLast4(last4(apiKey));
        row.setModelsJson(modelsJson);
        row.setWeight(weight);
        row.setMaxConcurrency(maxConcurrency);
        row.setStatus(STATUS_ACTIVE);
        row.setCreatedAt(now);
        channelMapper.insert(row);
        channelCatalog.evict();
        log.info(
                "upstream channel created",
                StructuredArguments.kv("event", "channel_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("channelId", row.getId()),
                StructuredArguments.kv("provider", provider),
                StructuredArguments.kv("operatorId", operatorId));
        return view(row);
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(action = "CHANNEL_UPDATE", targetType = "UPSTREAM_CHANNEL", targetId = "#p1")
    public ChannelView update(long operatorId, long channelId, @Valid UpdateChannelRequest request) {
        opsScope.requireAny("ADMIN");
        if (request.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "至少需要提供一个可修改字段");
        }
        requireChannel(channelId);
        // OPS-10: lock the channel table for this transaction so two concurrent disables of the last
        // two ACTIVE channels cannot both pass the "another active channel remains" guard; the
        // locked read also returns the fresh row with its current optimistic version.
        List<UpstreamChannelRow> lockedChannels = channelMapper.selectAllForUpdate();
        UpstreamChannelRow row = lockedChannels.stream()
                .filter(channel -> channel.getId() != null && channel.getId() == channelId)
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "上游通道不存在"));
        // OPS-9: audit before = the actual stored row (safe fields only, never key material).
        java.util.Map<String, Object> before = new java.util.LinkedHashMap<>();
        before.put("baseUrl", row.getBaseUrl());
        before.put("status", row.getStatus());
        before.put("weight", row.getWeight());
        before.put("maxConcurrency", row.getMaxConcurrency());
        before.put("apiKeyLast4", row.getApiKeyLast4());
        before.put("modelsJson", row.getModelsJson());
        com.bookfriend.gateway.aop.AuditBeforeContext.set(before);
        if (request.provider() != null) {
            row.setProvider(requireProvider(request.provider()));
        }
        if (request.baseUrl() != null) {
            row.setBaseUrl(validateBaseUrl(request.baseUrl()));
        }
        if (request.apiKey() != null) {
            String apiKey = requireApiKey(request.apiKey());
            Keyring.EncryptedSecret secret = keyring.encrypt(apiKey);
            row.setApiKeyCiphertext(secret.ciphertext());
            row.setApiKeyKid(secret.kid());
            row.setApiKeyLast4(last4(apiKey));
        }
        if (request.models() != null) {
            row.setModelsJson(validateModels(request.models()));
        }
        if (request.weight() != null) {
            if (request.weight() < 1) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "weight 必须大于 0");
            }
            row.setWeight(request.weight());
        }
        if (request.maxConcurrency() != null) {
            if (request.maxConcurrency() < 1) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "maxConcurrency 必须大于 0");
            }
            row.setMaxConcurrency(request.maxConcurrency());
        }
        if (request.status() != null) {
            if (!STATUS_ACTIVE.equals(request.status()) && !STATUS_DISABLED.equals(request.status())) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "status 仅支持 ACTIVE 或 DISABLED");
            }
            if (STATUS_DISABLED.equals(request.status())
                    && STATUS_ACTIVE.equals(row.getStatus())
                    && lockedChannels.stream()
                            .noneMatch(
                                    other -> other.getId() != channelId && STATUS_ACTIVE.equals(other.getStatus()))) {
                throw new ApiException(ErrorCode.CONFLICT, "至少需要保留一个启用中的上游通道；请先启用其它通道");
            }
            row.setStatus(request.status());
        }
        int updated = channelMapper.update(row);
        if (updated != 1) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        channelCatalog.evict();
        log.info(
                "upstream channel updated",
                StructuredArguments.kv("event", "channel_updated"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("channelId", channelId),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("keyRotated", request.apiKey() != null),
                StructuredArguments.kv("status", row.getStatus()));
        return view(row);
    }

    private UpstreamChannelRow requireChannel(long id) {
        UpstreamChannelRow row = channelMapper.selectById(id);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "上游通道不存在");
        }
        return row;
    }

    private static String requireProvider(String provider) {
        String trimmed = provider == null ? "" : provider.trim();
        if (trimmed.isEmpty() || trimmed.length() > 32) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "provider 不能为空且不超过 32 字");
        }
        return trimmed;
    }

    private static String requireApiKey(String apiKey) {
        String trimmed = apiKey == null ? "" : apiKey.trim();
        if (trimmed.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "apiKey 不能为空");
        }
        // OPS-18: a real upstream key has a minimum length and is printable ASCII (no spaces).
        if (trimmed.length() < 8) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "apiKey 长度至少 8 位");
        }
        if (trimmed.length() > API_KEY_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "apiKey 过长");
        }
        if (!trimmed.matches("^[\\x21-\\x7E]{8,512}$")) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "apiKey 含非法字符");
        }
        return trimmed;
    }

    private String validateBaseUrl(String rawBaseUrl) {
        String raw = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        if (raw.isEmpty() || raw.length() > 255) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "baseUrl 不能为空且不超过 255 字");
        }
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "baseUrl 不是合法 URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "baseUrl 仅支持 http 或 https");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "baseUrl 缺少主机名或包含不允许的片段");
        }
        List<String> allowedHosts = properties.getOps().getUpstreamAllowedHosts();
        if (!hostAllowed(uri.getHost(), allowedHosts)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "baseUrl 主机不在上游域名白名单内");
        }
        String normalized = uri.toString();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean hostAllowed(String host, List<String> allowedHosts) {
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            return false;
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        for (String entry : allowedHosts) {
            String pattern = entry == null ? "" : entry.trim().toLowerCase(Locale.ROOT);
            if (pattern.isEmpty()) {
                continue;
            }
            if (pattern.startsWith("*.")) {
                String suffix = pattern.substring(1);
                if (lowerHost.endsWith(suffix) && lowerHost.length() > suffix.length()) {
                    return true;
                }
            } else if (lowerHost.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private String validateModels(List<ModelEntry> models) {
        if (models == null || models.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "models 不能为空");
        }
        if (models.size() > 50) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "models 数量不能超过 50");
        }
        ArrayNode array = objectMapper.createArrayNode();
        for (ModelEntry model : models) {
            if (model == null
                    || model.id() == null
                    || model.id().isBlank()
                    || model.id().length() > 64) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "模型 id 不能为空且不超过 64 字");
            }
            if (model.contextWindow() == null
                    || model.contextWindow() <= 0
                    || model.maxOutputTokens() == null
                    || model.maxOutputTokens() <= 0) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "模型需要正的 contextWindow 与 maxOutputTokens");
            }
            ObjectNode node = objectMapper.createObjectNode();
            node.put("id", model.id().trim());
            node.put(
                    "display_name",
                    model.displayName() == null || model.displayName().isBlank()
                            ? model.id().trim()
                            : model.displayName().trim());
            node.put("context_window", model.contextWindow());
            node.put("max_output_tokens", model.maxOutputTokens());
            array.add(node);
        }
        try {
            return objectMapper.writeValueAsString(array);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize models", e);
        }
    }

    private ChannelView view(UpstreamChannelRow row) {
        return new ChannelView(
                row.getId(),
                row.getProvider(),
                row.getBaseUrl(),
                maskKey(row.getApiKeyLast4()),
                row.getWeight(),
                row.getMaxConcurrency(),
                row.getStatus(),
                readModels(row.getModelsJson()),
                row.getCreatedAt());
    }

    private List<ModelEntry> readModels(String modelsJson) {
        try {
            JsonNode root = objectMapper.readTree(modelsJson);
            List<ModelEntry> models = new ArrayList<>();
            if (root != null && root.isArray()) {
                for (JsonNode node : root) {
                    models.add(new ModelEntry(
                            node.path("id").asText(),
                            node.path("display_name").asText(node.path("id").asText()),
                            node.path("context_window").asInt(),
                            node.path("max_output_tokens").asInt()));
                }
            }
            return models;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("invalid models_json on upstream channel", e);
        }
    }

    private static String maskKey(String last4) {
        return last4 == null || last4.isBlank() ? "****" : "sk-..." + last4;
    }

    private static String last4(String apiKey) {
        // OPS-18: short keys never reveal themselves through the "last 4" hint.
        return apiKey.length() <= 8 ? "****" : apiKey.substring(apiKey.length() - 4);
    }

    /** Channel snapshot returned to ops; never contains plaintext or ciphertext key material. */
    public record ChannelView(
            Long id,
            String provider,
            String baseUrl,
            String apiKeyMasked,
            int weight,
            int maxConcurrency,
            String status,
            List<ModelEntry> models,
            Instant createdAt) {}

    public record ModelEntry(String id, String displayName, Integer contextWindow, Integer maxOutputTokens) {}

    public record CreateChannelRequest(
            @NotBlank @Size(max = 32) @Pattern(regexp = "[A-Za-z0-9._-]+")
            String provider,

            @NotBlank @Size(max = 255) String baseUrl,
            @NotBlank @Size(max = 512) String apiKey,
            @NotEmpty @Valid List<ModelEntry> models,
            @Min(1) @Max(10000) Integer weight,
            @Min(1) @Max(10000) Integer maxConcurrency) {}

    public record UpdateChannelRequest(
            @Size(max = 32) @Pattern(regexp = "[A-Za-z0-9._-]+")
            String provider,

            @Size(max = 255) String baseUrl,
            @Size(max = 512) String apiKey,
            @Valid List<ModelEntry> models,
            @Min(1) @Max(10000) Integer weight,
            @Min(1) @Max(10000) Integer maxConcurrency,
            String status) {

        public boolean isEmpty() {
            return provider == null
                    && baseUrl == null
                    && apiKey == null
                    && models == null
                    && weight == null
                    && maxConcurrency == null
                    && status == null;
        }
    }
}
