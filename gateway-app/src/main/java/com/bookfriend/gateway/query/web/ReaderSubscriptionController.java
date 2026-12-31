package com.bookfriend.gateway.query.web;

import com.bookfriend.gateway.auth.model.AuthPrincipal;
import com.bookfriend.gateway.billing.service.ReaderSubscriptionService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reader self-service subscription APIs: my plan, cancel auto-renew, manual renewal order. */
@RestController
@RequestMapping("/api/me/subscription")
@Tag(name = "Reader Queries", description = "读者钱包/账本/用量/通知/套餐查询")
public class ReaderSubscriptionController {

    private final ReaderSubscriptionService subscriptionService;

    public ReaderSubscriptionController(ReaderSubscriptionService subscriptionService) {
        this.subscriptionService = subscriptionService;
    }

    @GetMapping
    public ReaderSubscriptionService.SubscriptionView mySubscription(@AuthenticationPrincipal AuthPrincipal principal) {
        return subscriptionService.view(principal.userId());
    }

    @PostMapping("/cancel-renewal")
    public ReaderSubscriptionService.SubscriptionView cancelRenewal(@AuthenticationPrincipal AuthPrincipal principal) {
        return subscriptionService.cancelRenewal(principal.userId());
    }

    @PostMapping("/renew")
    @ResponseStatus(HttpStatus.CREATED)
    public ReaderSubscriptionService.RenewalOrderView renew(@AuthenticationPrincipal AuthPrincipal principal) {
        return subscriptionService.createManualRenewalOrder(principal.userId());
    }
}
