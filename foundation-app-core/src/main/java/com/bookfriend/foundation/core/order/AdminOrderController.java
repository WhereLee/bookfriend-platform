package com.bookfriend.foundation.core.order;

import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import java.time.LocalDateTime;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/orders")
public class AdminOrderController {

    private final OrderService orders;
    private final OrderViewAssembler views;

    public AdminOrderController(OrderService orders, OrderViewAssembler views) {
        this.orders = orders;
        this.views = views;
    }

    @GetMapping
    public OrderViews.Page list(@RequestParam(required = false) Long userId,
                                @RequestParam(required = false) String orderNo,
                                @RequestParam(required = false) String status,
                                @RequestParam(required = false) String createdFrom,
                                @RequestParam(required = false) String createdTo,
                                @RequestParam(defaultValue = "0") int page,
                                @RequestParam(defaultValue = "20") int size) {
        LocalDateTime from = OrderQueryParams.parseTime(createdFrom, "createdFrom");
        LocalDateTime to = OrderQueryParams.parseTime(createdTo, "createdTo");
        return OrderViews.page(orders.searchAdmin(userId, orderNo, status, from, to, page, size));
    }

    @GetMapping("/{id}")
    public OrderViews.Detail get(@PathVariable long id) {
        Order order = orders.get(id);
        if (order == null) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        return views.detail(order);
    }
}
