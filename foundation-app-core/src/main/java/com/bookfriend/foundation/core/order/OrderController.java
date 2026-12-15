package com.bookfriend.foundation.core.order;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.service.OrderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.LocalDateTime;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orders;
    private final OrderViewAssembler views;

    public OrderController(OrderService orders, OrderViewAssembler views) {
        this.orders = orders;
        this.views = views;
    }

    @PostMapping
    public ResponseEntity<OrderViews.Summary> create(@Valid @RequestBody CreateOrderRequest body,
                                                     @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                     Authentication authentication) {
        Order order = orders.create(CurrentUser.id(authentication), body.productId(),
                body.quantity() == null ? 1 : body.quantity(), idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(OrderViews.summary(order));
    }

    @GetMapping
    public OrderViews.Page list(@RequestParam(required = false) String status,
                                @RequestParam(required = false) String createdFrom,
                                @RequestParam(required = false) String createdTo,
                                @RequestParam(defaultValue = "0") int page,
                                @RequestParam(defaultValue = "20") int size,
                                Authentication authentication) {
        long userId = CurrentUser.id(authentication);
        LocalDateTime from = OrderQueryParams.parseTime(createdFrom, "createdFrom");
        LocalDateTime to = OrderQueryParams.parseTime(createdTo, "createdTo");
        return OrderViews.page(orders.searchUser(userId, status, from, to, page, size));
    }

    @GetMapping("/{id}")
    public OrderViews.Detail get(@PathVariable long id, Authentication authentication) {
        Order order = orders.getOwned(CurrentUser.id(authentication), id);
        return views.detail(order);
    }

    @PostMapping("/{id}/cancel")
    public OrderViews.Summary cancel(@PathVariable long id, Authentication authentication) {
        return OrderViews.summary(orders.cancel(CurrentUser.id(authentication), id));
    }

    public record CreateOrderRequest(@Min(1) long productId, @Min(1) @Max(10) Integer quantity) {
    }
}
