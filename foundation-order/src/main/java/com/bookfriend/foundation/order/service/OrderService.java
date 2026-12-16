package com.bookfriend.foundation.order.service;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderPage;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.persistence.OrderMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    private static final int MAX_PAGE_SIZE = 100;

    private final OrderMapper orders;
    private final ProductService products;
    private final OutboxWriter outbox;
    private final AuditService audit;
    private final LegacyHashPolicy legacyHashPolicy;
    private final Clock clock;
    private final OrderPaymentPort paymentPort;

    @org.springframework.beans.factory.annotation.Autowired
    public OrderService(OrderMapper orders, ProductService products, OutboxWriter outbox,
                        AuditService audit, LegacyHashPolicy legacyHashPolicy, Clock clock,
                        ObjectProvider<OrderPaymentPort> paymentPorts) {
        this(orders, products, outbox, audit, legacyHashPolicy, clock,
                paymentPorts.getIfAvailable());
    }

    public OrderService(OrderMapper orders, ProductService products, OutboxWriter outbox,
                        AuditService audit, LegacyHashPolicy legacyHashPolicy, Clock clock) {
        this(orders, products, outbox, audit, legacyHashPolicy, clock,
                (OrderPaymentPort) null);
    }

    OrderService(OrderMapper orders, ProductService products, OutboxWriter outbox,
                 AuditService audit, LegacyHashPolicy legacyHashPolicy, Clock clock,
                 OrderPaymentPort paymentPort) {
        this.orders = orders;
        this.products = products;
        this.outbox = outbox;
        this.audit = audit;
        this.legacyHashPolicy = legacyHashPolicy;
        this.clock = clock;
        this.paymentPort = paymentPort;
    }

    public OrderService(OrderMapper orders, ProductService products, OutboxWriter outbox,
                        AuditService audit, Clock clock) {
        this(orders, products, outbox, audit, new LegacyHashPolicy(""), clock);
    }

    @Transactional
    public Order create(long userId, long productId, int quantity, String idempotencyKey) {
        return createInternal(userId, productId, quantity, idempotencyKey, null, null);
    }

    @Transactional
    public Order createAtPrice(long userId, long productId, int quantity, String idempotencyKey,
                               long amountCents) {
        return createInternal(userId, productId, quantity, idempotencyKey, amountCents, null);
    }

    @Transactional
    public Order createAtPrice(long userId, long productId, int quantity, String idempotencyKey,
                               long amountCents, LocalDateTime expiresAt) {
        return createInternal(userId, productId, quantity, idempotencyKey, amountCents, expiresAt);
    }

    private Order createInternal(long userId, long productId, int quantity, String idempotencyKey,
                                 Long amountOverride, LocalDateTime expiresAt) {
        String key = requireKey(idempotencyKey);
        if (quantity < 1 || quantity > 10) {
            throw new OrderExceptions.OrderStateConflictException("购买数量需在 1-10 之间");
        }
        String requestHash = RequestFingerprint.of("order", productId, quantity,
                amountOverride, expiresAt == null ? null : expiresAt.toString());
        LocalDateTime now = LocalDateTime.now(clock);
        Order existing = orders.findByUserAndKey(userId, key);
        if (existing != null) {
            return verifyIdempotentReplay(existing, productId, quantity, requestHash, now);
        }
        Product product = products.findActive(productId);
        if (product == null) {
            throw new OrderExceptions.ProductUnavailableException("商品不存在或已下架");
        }
        long amountCents = amountOverride != null ? amountOverride : product.priceCents() * quantity;
        if (amountCents <= 0) {
            throw new OrderExceptions.OrderStateConflictException("订单金额必须为正");
        }
        String orderNo = "ORD-" + UUID.randomUUID();
        String snapshot = "{\"sku\":\"" + escape(product.sku()) + "\",\"name\":\""
                + escape(product.name()) + "\",\"tokenAmount\":" + product.tokenAmount() + "}";
        try {
            orders.insert(orderNo, userId, productId, snapshot, quantity, amountCents,
                    OrderStatus.PENDING_PAYMENT.name(), key, requestHash, now, expiresAt);
        } catch (DuplicateKeyException error) {
            Order raced = orders.findForShareByUserAndKey(userId, key);
            if (raced != null) {
                return verifyIdempotentReplay(raced, productId, quantity, requestHash, now);
            }
            throw new OrderExceptions.OrderStateConflictException("订单号冲突");
        }
        long orderId = orders.lastInsertId();
        orders.insertItem(orderId, productId, product.sku(), product.name(),
                product.tokenAmount(), quantity, amountCents / quantity);
        return orders.findById(orderId);
    }

    public Order findByUserAndKey(long userId, String key) {
        return orders.findByUserAndKey(userId, key);
    }

    private Order verifyIdempotentReplay(Order existing, long productId, int quantity,
                                         String requestHash, LocalDateTime now) {
        if (existing.productId() != productId || existing.quantity() != quantity) {
            throw new OrderExceptions.OrderStateConflictException("幂等键已用于其他订单");
        }
        if (existing.requestHash() != null) {
            if (!existing.requestHash().equals(requestHash)) {
                throw new OrderExceptions.OrderStateConflictException("幂等键请求参数不一致");
            }
            return existing;
        }
        if (!legacyHashPolicy.allowsNullHash(now)) {
            throw new OrderExceptions.OrderStateConflictException(
                    "旧幂等记录已超过兼容截止时间，请更换 Idempotency-Key");
        }
        return existing;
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

    public OrderPage searchUser(long userId, String status, LocalDateTime from, LocalDateTime to,
                                int page, int size) {
        int safePage = normalizePage(page);
        int safeSize = normalizeSize(size);
        String normalizedStatus = normalizeStatus(status);
        validateRange(from, to);
        long total = orders.countByUser(userId, normalizedStatus, from, to);
        List<Order> items = orders.searchByUser(userId, normalizedStatus, from, to,
                safeSize, (long) safePage * safeSize);
        return new OrderPage(items, safePage, safeSize, total);
    }

    public OrderPage searchAdmin(Long userId, String orderNo, String status, LocalDateTime from,
                                 LocalDateTime to, int page, int size) {
        int safePage = normalizePage(page);
        int safeSize = normalizeSize(size);
        String normalizedStatus = normalizeStatus(status);
        validateRange(from, to);
        String normalizedOrderNo = orderNo == null || orderNo.isBlank() ? null : orderNo.trim();
        long total = orders.countAdmin(userId, normalizedOrderNo, normalizedStatus, from, to);
        List<Order> items = orders.searchAdmin(userId, normalizedOrderNo, normalizedStatus, from,
                to, safeSize, (long) safePage * safeSize);
        return new OrderPage(items, safePage, safeSize, total);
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
    public Order cancel(long userId, long orderId) {
        Order locked = orders.lockById(orderId);
        if (locked == null || locked.userId() != userId) {
            throw new OrderExceptions.OrderNotFoundException("订单不存在");
        }
        if (locked.status() == OrderStatus.CLOSED) {
            return locked;
        }
        if (locked.status() != OrderStatus.PENDING_PAYMENT
                && locked.status() != OrderStatus.CREATED) {
            throw new OrderExceptions.OrderStateConflictException("当前订单状态不可取消");
        }
        if (paymentPort != null && paymentPort.hasInFlightPayment(orderId)) {
            throw new OrderExceptions.OrderStateConflictException("支付处理中，暂不可取消");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (orders.close(orderId, now) == 0) {
            throw new OrderExceptions.OrderStateConflictException("订单状态已变化");
        }
        if (paymentPort != null) {
            paymentPort.closeActivePayments(orderId, "ORDER_CANCELLED", now);
        }
        outbox.append("order", orderId, "order.closed",
                "{\"orderId\":" + orderId + ",\"reason\":\"CANCELLED\"}", now);
        audit.append("USER", userId, "ORDER_CANCEL", "order", orderId,
                "{\"reason\":\"CANCELLED\"}");
        return orders.findById(orderId);
    }

    @Transactional
    public int closeExpired(int timeoutMinutes, int limit) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Order> expired = orders.findExpired(now.minusMinutes(timeoutMinutes), now, limit);
        int closed = 0;
        for (Order order : expired) {
            Order locked = orders.lockById(order.id());
            if (locked == null || locked.status() != OrderStatus.PENDING_PAYMENT) {
                continue;
            }
            if (paymentPort != null && paymentPort.hasInFlightPayment(order.id())) {
                continue;
            }
            if (orders.close(order.id(), now) == 0) {
                continue;
            }
            if (paymentPort != null) {
                paymentPort.closeActivePayments(order.id(), "ORDER_TIMEOUT", now);
            }
            outbox.append("order", order.id(), "order.closed",
                    "{\"orderId\":" + order.id() + ",\"reason\":\"TIMEOUT\"}", now);
            closed++;
        }
        return closed;
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank() || key.length() > 64) {
            throw new OrderExceptions.OrderStateConflictException("缺少或非法的 Idempotency-Key");
        }
        return key.trim();
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        try {
            return OrderStatus.valueOf(status.trim().toUpperCase(java.util.Locale.ROOT)).name();
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("非法订单状态: " + status);
        }
    }

    private static int normalizePage(int page) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        return page;
    }

    private static int normalizeSize(int size) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        return size;
    }

    private static void validateRange(LocalDateTime from, LocalDateTime to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("创建时间范围不合法");
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
