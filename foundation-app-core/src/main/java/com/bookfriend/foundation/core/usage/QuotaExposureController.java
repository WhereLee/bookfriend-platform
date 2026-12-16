package com.bookfriend.foundation.core.usage;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.quota.service.QuotaExposureService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class QuotaExposureController {

    private final QuotaExposureService exposure;

    public QuotaExposureController(QuotaExposureService exposure) {
        this.exposure = exposure;
    }

    @GetMapping("/quota/unbilled")
    public QuotaExposureService.UnbilledView unbilled(Authentication authentication) {
        return exposure.unbilled(CurrentUser.id(authentication));
    }

    @PostMapping("/quota/unbilled/repay")
    public QuotaExposureService.RepayResult repay(Authentication authentication) {
        return exposure.repay(CurrentUser.id(authentication));
    }

    @GetMapping("/admin/quota/unbilled")
    public QuotaExposureService.UnbilledOverview adminUnbilled(
            @RequestParam(defaultValue = "50") int limit) {
        return exposure.overview(limit);
    }

    @GetMapping("/admin/quota/unbilled/{userId}")
    public QuotaExposureService.UnbilledView adminUserUnbilled(@PathVariable long userId) {
        return exposure.unbilled(userId);
    }

    @PostMapping("/admin/quota/unbilled/adjustments")
    public QuotaExposureService.AdjustmentView adjust(Authentication authentication,
                                                      @Valid @RequestBody AdjustmentRequest request) {
        return exposure.adjustUnbilled(CurrentUser.id(authentication), request.batchKey(),
                request.userId(), request.amountCredits(), request.reason());
    }

    @GetMapping("/admin/quota/credit-limits")
    public QuotaExposureService.CreditLimitList limits(
            @RequestParam(defaultValue = "100") int limit) {
        return exposure.listLimits(limit);
    }

    @GetMapping("/admin/quota/credit-limits/{userId}")
    public QuotaExposureService.CreditLimitView limit(@PathVariable long userId) {
        return exposure.limitFor(userId);
    }

    @PutMapping("/admin/quota/credit-limits/{userId}")
    public QuotaExposureService.CreditLimitView setLimit(Authentication authentication,
                                                         @PathVariable long userId,
                                                         @Valid @RequestBody CreditLimitRequest request) {
        return exposure.setLimit(CurrentUser.id(authentication), userId,
                request.creditLimitCredits(), request.reason());
    }

    public record AdjustmentRequest(@NotBlank @Size(max = 64) String batchKey,
                                    @NotNull @Positive Long userId,
                                    @Positive Long amountCredits,
                                    @NotBlank @Size(max = 500) String reason) {
    }

    public record CreditLimitRequest(@NotNull @Min(0) Long creditLimitCredits,
                                     @Size(max = 200) String reason) {
    }
}
