package com.bookfriend.foundation.core.flashsale;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.domain.ActivityStats;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
import com.bookfriend.foundation.flashsale.service.FlashSaleStockCache;
import com.bookfriend.foundation.order.domain.Order;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class FlashSaleController {

    private final FlashSaleService flashSales;

    public FlashSaleController(FlashSaleService flashSales) {
        this.flashSales = flashSales;
    }

    @PostMapping("/admin/flashsales")
    public ResponseEntity<ActivityView> create(@Valid @RequestBody CreateActivityRequest body) {
        Activity activity = flashSales.create(body.productId(), body.name(), body.discountBp(),
                body.quota(), body.perUserLimit(), body.startsAt(), body.endsAt(),
                body.paymentTimeoutMinutes());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ActivityView.from(flashSales.stats(activity.id())));
    }

    @GetMapping("/flashsales")
    public List<ActivityView> list() {
        return flashSales.listActiveStats().stream().map(ActivityView::from).toList();
    }

    @GetMapping("/flashsales/{id}")
    public ActivityView get(@PathVariable long id) {
        return ActivityView.from(flashSales.stats(id));
    }

    @PostMapping("/flashsales/{id}/orders")
    public ResponseEntity<FlashOrderView> purchase(@PathVariable long id,
                                                   @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                   Authentication authentication) {
        Order order = flashSales.purchase(CurrentUser.id(authentication), id, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(FlashOrderView.from(order));
    }

    @GetMapping("/admin/flashsales")
    public List<ActivityView> adminList() {
        return flashSales.listAllStats().stream().map(ActivityView::from).toList();
    }

    @GetMapping("/admin/flashsales/{id}")
    public ActivityView adminGet(@PathVariable long id) {
        return ActivityView.from(flashSales.stats(id));
    }

    @PostMapping("/admin/flashsales/{id}/reconcile")
    public ReconcileView reconcile(@PathVariable long id) {
        FlashSaleStockCache.ReconcileResult result = flashSales.reconcileActivity(id);
        return new ReconcileView(id, result.repaired(), result.redisBefore(),
                result.dbRemaining(), result.redisUnavailable());
    }

    @PostMapping("/admin/flashsales/{id}/rebuild-cache")
    public ActivityView rebuildCache(@PathVariable long id) {
        return ActivityView.from(flashSales.rebuildActivityCache(id));
    }

    @PatchMapping("/admin/flashsales/{id}")
    public ActivityView update(@PathVariable long id,
                               @Valid @RequestBody UpdateActivityRequest body) {
        return ActivityView.from(flashSales.updateActivity(id, body.name(), body.discountBp(),
                body.quota(), body.perUserLimit(), body.paymentTimeoutMinutes(), body.startsAt(),
                body.endsAt()));
    }

    @PostMapping("/admin/flashsales/{id}/end")
    public ActivityView end(@PathVariable long id) {
        return ActivityView.from(flashSales.endActivity(id));
    }

    public record CreateActivityRequest(
            @Min(1) long productId,
            @NotBlank @Size(max = 100) String name,
            @Min(0) @Max(10000) int discountBp,
            @Min(1) int quota,
            @Min(1) int perUserLimit,
            @NotNull LocalDateTime startsAt,
            @NotNull LocalDateTime endsAt,
            @Min(1) @Max(1440) Integer paymentTimeoutMinutes) {
    }

    public record UpdateActivityRequest(
            @Size(max = 100) String name,
            @Min(0) @Max(10000) Integer discountBp,
            @Min(1) Integer quota,
            @Min(1) Integer perUserLimit,
            @Min(1) @Max(1440) Integer paymentTimeoutMinutes,
            LocalDateTime startsAt,
            LocalDateTime endsAt) {
    }

    public record ActivityView(long id, long productId, String name, int discountBp, int quota,
                               int sold, int remaining, int perUserLimit,
                               int paymentTimeoutMinutes, LocalDateTime startsAt,
                               LocalDateTime endsAt, String status, String effectiveStatus,
                               int progressBp, long activeOrders, long releasedCount,
                               long timeoutReleasedCount) {
        static ActivityView from(ActivityStats stats) {
            Activity activity = stats.activity();
            return new ActivityView(activity.id(), activity.productId(), activity.name(),
                    activity.discountBp(), activity.quota(), activity.sold(), stats.remaining(),
                    activity.perUserLimit(), activity.paymentTimeoutMinutes(),
                    activity.startsAt(), activity.endsAt(), activity.status(),
                    stats.effectiveStatus(), stats.progressBp(), stats.activeOrders(),
                    stats.releasedCount(), stats.timeoutReleasedCount());
        }
    }

    public record FlashOrderView(long id, String orderNo, long productId, long amountCents,
                                 String status, LocalDateTime expiresAt) {
        static FlashOrderView from(Order order) {
            return new FlashOrderView(order.id(), order.orderNo(), order.productId(),
                    order.amountCents(), order.status().name(), order.expiresAt());
        }
    }

    public record ReconcileView(long activityId, boolean repaired, Integer redisBefore,
                                int dbRemaining, boolean redisUnavailable) {
    }
}
