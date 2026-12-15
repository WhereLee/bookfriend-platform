package com.bookfriend.foundation.core.pricing;

import com.bookfriend.foundation.quota.domain.PricingRuleAdmin;
import com.bookfriend.foundation.quota.service.PricingAdminService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/pricing-rules")
public class AdminPricingController {

    private final PricingAdminService pricing;

    public AdminPricingController(PricingAdminService pricing) {
        this.pricing = pricing;
    }

    @GetMapping
    public List<PricingRuleAdmin> list() {
        return pricing.list();
    }

    @PostMapping
    public ResponseEntity<PricingRuleAdmin> create(@Valid @RequestBody CreatePricingRequest body) {
        PricingRuleAdmin created = pricing.create(body.provider(), body.model(),
                body.inputCreditsPerK(), body.outputCreditsPerK(), body.reasoningCreditsPerK(),
                body.cachedCreditsPerK(), body.effectiveFrom(), body.active());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PostMapping("/{id}/deactivate")
    public PricingRuleAdmin deactivate(@PathVariable long id) {
        return pricing.deactivate(id);
    }

    public record CreatePricingRequest(
            @NotBlank @Size(max = 64) String provider,
            @NotBlank @Size(max = 64) String model,
            @Min(0) long inputCreditsPerK,
            @Min(0) long outputCreditsPerK,
            @Min(0) long reasoningCreditsPerK,
            @Min(0) long cachedCreditsPerK,
            @NotNull LocalDateTime effectiveFrom,
            Boolean active) {
    }
}
