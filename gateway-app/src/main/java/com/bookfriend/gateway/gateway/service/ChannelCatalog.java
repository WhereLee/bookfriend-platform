package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.config.MetadataCache;
import com.bookfriend.gateway.gateway.upstream.mapper.UpstreamChannelMapper;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Reads active upstream channels and resolves model -> channels. The runtime projection excludes
 * API key ciphertext columns (OPS-21); results are cached for the metadata TTL and evicted on
 * every ops channel write so disabling a channel takes effect immediately.
 */
@Service
public class ChannelCatalog {

    private static final String CACHE_KEY = "channel:catalog";

    private final UpstreamChannelMapper channelMapper;
    private final ObjectMapper objectMapper;
    private final MetadataCache metadataCache;

    public ChannelCatalog(UpstreamChannelMapper channelMapper, ObjectMapper objectMapper, MetadataCache metadataCache) {
        this.channelMapper = channelMapper;
        this.objectMapper = objectMapper;
        this.metadataCache = metadataCache;
    }

    /** MONEY-7: the active-channel list is cached for the metadata TTL (ops writes evict it). */
    public List<ChannelBinding> activeBindings() {
        return metadataCache.getOrLoad(CACHE_KEY, this::loadBindings);
    }

    private List<ChannelBinding> loadBindings() {
        List<ChannelBinding> bindings = new ArrayList<>();
        for (UpstreamChannelRow row : channelMapper.selectActive()) {
            bindings.add(new ChannelBinding(row, parseModels(row)));
        }
        return List.copyOf(bindings);
    }

    /** Drops the cached catalog so channel writes are visible to every request path immediately. */
    public void evict() {
        metadataCache.invalidate(CACHE_KEY);
    }

    public List<ChannelBinding> channelsForModel(String modelId) {
        List<ChannelBinding> matches = new ArrayList<>();
        for (ChannelBinding binding : activeBindings()) {
            if (binding.models().stream().anyMatch(spec -> spec.id().equals(modelId))) {
                matches.add(binding);
            }
        }
        return matches;
    }

    public List<ModelSpec> listModels() {
        Map<String, ModelSpec> byId = new LinkedHashMap<>();
        for (ChannelBinding binding : activeBindings()) {
            for (ModelSpec spec : binding.models()) {
                byId.putIfAbsent(spec.id(), spec);
            }
        }
        return List.copyOf(byId.values());
    }

    public ModelSpec findModel(String modelId) {
        return listModels().stream()
                .filter(spec -> spec.id().equals(modelId))
                .findFirst()
                .orElse(null);
    }

    private List<ModelSpec> parseModels(UpstreamChannelRow row) {
        try {
            JsonNode root = objectMapper.readTree(row.getModelsJson());
            if (!root.isArray()) {
                throw new IllegalStateException(
                        "upstream_channels.models_json must be a JSON array (channel " + row.getId() + ")");
            }
            List<ModelSpec> specs = new ArrayList<>();
            for (JsonNode node : root) {
                if (!node.path("id").isTextual() || node.path("id").asText().isBlank()) {
                    throw new IllegalStateException("model entry without id in channel " + row.getId());
                }
                ModelSpec spec = ModelSpec.fromJson(node, row.getProvider(), row.getCreatedAt());
                if (spec.contextWindow() <= 0 || spec.maxOutputTokens() <= 0) {
                    throw new IllegalStateException("model " + spec.id()
                            + " in channel " + row.getId()
                            + " requires positive context_window and max_output_tokens");
                }
                specs.add(spec);
            }
            return List.copyOf(specs);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("invalid models_json for channel " + row.getId(), e);
        }
    }
}
