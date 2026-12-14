package com.bookfriend.foundation.core.flashsale;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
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
                body.quota(), body.perUserLimit(), body.startsAt(), body.endsAt());
        return ResponseEntity.status(HttpStatus.CREATED).body(ActivityView.from(activity));
    }

    @GetMapping("/flashsales")
    public List<ActivityView> list() {
        return flashSales.listActive().stream().map(ActivityView::from).toList();
    }

    @GetMapping("/flashsales/{id}")
    public ActivityView get(@PathVariable long id) {
        return ActivityView.from(flashSales.get(id));
    }

    @PostMapping("/flashsales/{id}/orders")
    public ResponseEntity<FlashOrderView> purchase(@PathVariable long id,
                                                   @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                   Authentication authentication) {
        Order order = flashSales.purchase(CurrentUser.id(authentication), id, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(FlashOrderView.from(order));
    }

    public record CreateActivityRequest(
            @Min(1) long productId,
            @NotBlank @Size(max = 100) String name,
            @Min(0) @Max(10000) int discountBp,
            @Min(1) int quota,
            @Min(1) int perUserLimit,
            @NotNull LocalDateTime startsAt,
            @NotNull LocalDateTime endsAt) {
    }

    public record ActivityView(long id, long productId, String name, int discountBp, int quota,
                               int sold, int perUserLimit, LocalDateTime startsAt,
                               LocalDateTime endsAt, String status) {
        static ActivityView from(Activity activity) {
            return new ActivityView(activity.id(), activity.productId(), activity.name(),
                    activity.discountBp(), activity.quota(), activity.sold(),
                    activity.perUserLimit(), activity.startsAt(), activity.endsAt(),
                    activity.status());
        }
    }

    public record FlashOrderView(long id, String orderNo, long productId, long amountCents,
                                 String status) {
        static FlashOrderView from(Order order) {
            return new FlashOrderView(order.id(), order.orderNo(), order.productId(),
                    order.amountCents(), order.status().name());
        }
    }
}
