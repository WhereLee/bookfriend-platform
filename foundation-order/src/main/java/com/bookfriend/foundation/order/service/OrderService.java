package com.bookfriend.foundation.order.service;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.persistence.OrderMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    private final OrderMapper orders;
    private final ProductService products;
    private final OutboxWriter outbox;
    private final Clock clock;

    public OrderService(OrderMapper orders, ProductService products, OutboxWriter outbox, Clock clock) {
        this.orders = orders;
        this.products = products;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional
    public Order create(long userId, long productId, int quantity, String idempotencyKey) {
        return createInternal(userId, productId, quantity, idempotencyKey, null);
    }

    @Transactional
    public Order createAtPrice(long userId, long productId, int quantity, String idempotencyKey,
                               long amountCents) {
        return createInternal(userId, productId, quantity, idempotencyKey, amountCents);
    }

    private Order createInternal(long userId, long productId, int quantity, String idempotencyKey,
                                 Long amountOverride) {
        String key = requireKey(idempotencyKey);
        if (quantity < 1 || quantity > 10) {
            throw new OrderExceptions.OrderStateConflictException("数量需在 1-10 之间");
        }
        Order existing = orders.findByUserAndKey(userId, key);
        if (existing != null) {
            return existing;
        }
        Product product = products.findActive(productId);
        if (product == null) {
            throw new OrderExceptions.ProductUnavailableException("商品不存在或已下架");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        long amountCents = amountOverride != null ? amountOverride : product.priceCents() * quantity;
        if (amountCents <= 0) {
            throw new OrderExceptions.OrderStateConflictException("订单金额必须为正");
        }
        String orderNo = "ORD-" + UUID.randomUUID();
        String snapshot = "{\"sku\":\"" + escape(product.sku()) + "\",\"name\":\""
                + escape(product.name()) + "\",\"tokenAmount\":" + product.tokenAmount() + "}";
        try {
            orders.insert(orderNo, userId, productId, snapshot, quantity, amountCents,
                    OrderStatus.PENDING_PAYMENT.name(), key, now);
        } catch (DuplicateKeyException error) {
            Order raced = orders.findByUserAndKey(userId, key);
            if (raced != null) {
                return raced;
            }
            throw new OrderExceptions.OrderStateConflictException("订单创建冲突");
        }
        long orderId = orders.lastInsertId();
        orders.insertItem(orderId, productId, product.sku(), product.name(),
                product.tokenAmount(), quantity, amountCents / quantity);
        return orders.findById(orderId);
    }

    public Order findByUserAndKey(long userId, String key) {
        return orders.findByUserAndKey(userId, key);
    }

    public Order getOwned(long userId, long orderId) {
        Order order = orders.findById(orderId);
        if (order == null || order.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        return order;
    }

    public Order get(long orderId) {
        return orders.findById(orderId);
    }


    public Order lockById(long orderId) {
        return orders.lockById(orderId);
    }

    public List<Order> list(long userId) {
        return orders.listByUser(userId);
    }

    public OrderItem item(long orderId) {
        return orders.findItem(orderId);
    }

    @Transactional
    public void markPaid(long orderId) {
        if (orders.markPaid(orderId, LocalDateTime.now(clock)) == 0) {
            throw new OrderExceptions.OrderStateConflictException("订单状态不允许支付");
        }
    }

    @Transactional
    public boolean markFulfilled(long orderId) {
        return orders.markFulfilled(orderId, LocalDateTime.now(clock)) > 0;
    }

    @Transactional
    public void markRefunded(long orderId) {
        if (orders.markRefunded(orderId, LocalDateTime.now(clock)) == 0) {
            throw new OrderExceptions.OrderStateConflictException("订单状态不允许退款");
        }
    }

    @Transactional
    public int closeExpired(int timeoutMinutes, int limit) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Order> expired = orders.findExpired(now.minusMinutes(timeoutMinutes), limit);
        int closed = 0;
        for (Order order : expired) {
            if (orders.close(order.id(), now) > 0) {
                outbox.append("order", order.id(), "order.closed",
                        "{\"orderId\":" + order.id() + "}", now);
                closed++;
            }
        }
        return closed;
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 64) {
            throw new OrderExceptions.OrderStateConflictException("缺少或非法的 Idempotency-Key");
        }
        return key.trim();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
