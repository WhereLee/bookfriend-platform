package com.bookfriend.gateway.gateway.web;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.gateway.service.ChannelCatalog;
import com.bookfriend.gateway.gateway.service.ModelSpec;
import com.bookfriend.gateway.metering.service.PricingService;
import com.bookfriend.gateway.port.EntitlementQuery;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** OpenAI-compatible model listing extended with context window / max output metadata. */
@RestController
@RequestMapping("/v1/models")
@Tag(name = "Gateway", description = "OpenAI 兼容模型列表")
public class ModelsController {

    private final ChannelCatalog catalog;
    private final EntitlementQuery entitlementQuery;
    private final PricingService pricingService;

    public ModelsController(ChannelCatalog catalog, EntitlementQuery entitlementQuery, PricingService pricingService) {
        this.catalog = catalog;
        this.entitlementQuery = entitlementQuery;
        this.pricingService = pricingService;
    }

    @GetMapping
    public ModelList list(@AuthenticationPrincipal AuthPrincipal principal) {
        // MONEY-7: one entitlement snapshot per request instead of one lookup per model.
        EntitlementQuery.EntitlementSnapshot snapshot = snapshot(principal);
        List<ModelObject> data = catalog.listModels().stream()
                .map(spec -> toModel(spec, snapshot.allowsModel(spec.id())))
                .toList();
        return new ModelList("list", data);
    }

    @GetMapping("/{id}")
    public ModelObject get(@PathVariable String id, @AuthenticationPrincipal AuthPrincipal principal) {
        ModelSpec spec = catalog.findModel(id);
        if (spec == null) {
            throw new ApiException(ErrorCode.MODEL_NOT_FOUND, "模型不存在");
        }
        return toModel(spec, snapshot(principal).allowsModel(spec.id()));
    }

    private EntitlementQuery.EntitlementSnapshot snapshot(AuthPrincipal principal) {
        if (principal == null) {
            // AUTH-12: fail closed — an unauthenticated caller never sees the catalog as allowed.
            throw new ApiException(ErrorCode.TOKEN_INVALID, "缺少访问令牌");
        }
        return entitlementQuery.snapshot(principal.userId());
    }

    private ModelObject toModel(ModelSpec spec, boolean allowed) {
        return new ModelObject(
                spec.id(),
                "model",
                spec.created(),
                spec.provider(),
                spec.contextWindow(),
                spec.maxOutputTokens(),
                spec.displayName(),
                allowed,
                pricingService.multiplierFor(spec.id()));
    }

    public record ModelList(String object, List<ModelObject> data) {}

    public record ModelObject(
            String id,
            String object,
            long created,
            @JsonProperty("owned_by") String ownedBy,
            @JsonProperty("context_window") int contextWindow,
            @JsonProperty("max_output_tokens") int maxOutputTokens,
            @JsonProperty("display_name") String displayName,
            boolean allowed,

            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("x_bf_multiplier")
            Double bfMultiplier) {}
}
