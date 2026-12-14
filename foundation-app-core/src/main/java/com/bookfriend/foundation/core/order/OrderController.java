package com.bookfriend.foundation.core.order;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.service.OrderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    public ResponseEntity<OrderView> create(@Valid @RequestBody CreateOrderRequest body,
                                            @RequestHeader("Idempotency-Key") String idempotencyKey,
                                            Authentication authentication) {
        Order order = orders.create(CurrentUser.id(authentication), body.productId(),
                body.quantity() == null ? 1 : body.quantity(), idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(OrderView.from(order));
    }

    @GetMapping
    public List<OrderView> list(Authentication authentication) {
        return orders.list(CurrentUser.id(authentication)).stream().map(OrderView::from).toList();
    }

    @GetMapping("/{id}")
    public OrderView get(@PathVariable long id, Authentication authentication) {
        return OrderView.from(orders.getOwned(CurrentUser.id(authentication), id));
    }

    public record CreateOrderRequest(@Min(1) long productId, @Min(1) @Max(10) Integer quantity) {
    }

    public record OrderView(long id, String orderNo, long productId, int quantity, long amountCents,
                            String status, LocalDateTime createdAt, LocalDateTime paidAt) {
        static OrderView from(Order order) {
            return new OrderView(order.id(), order.orderNo(), order.productId(), order.quantity(),
                    order.amountCents(), order.status().name(), order.createdAt(), order.paidAt());
        }
    }
}
