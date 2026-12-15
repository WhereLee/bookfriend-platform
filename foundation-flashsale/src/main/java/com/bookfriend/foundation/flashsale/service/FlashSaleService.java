package com.bookfriend.foundation.flashsale.service;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.domain.Allocation;
import com.bookfriend.foundation.flashsale.persistence.ActivityMapper;
import com.bookfriend.foundation.flashsale.persistence.AllocationMapper;
import com.bookfriend.foundation.flashsale.persistence.UserQuotaMapper;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class FlashSaleService {

    private final ActivityMapper activities;
    private final AllocationMapper allocations;
    private final UserQuotaMapper userQuotas;
    private final ProductService products;
    private final OrderService orders;
    private final AuditService audit;
    private final MeterRegistry metrics;
    private final FlashSaleStockCache stockCache;
    private final Clock clock;

    public FlashSaleService(ActivityMapper activities, AllocationMapper allocations,
                            UserQuotaMapper userQuotas, ProductService products,
                            OrderService orders, AuditService audit, MeterRegistry metrics,
                            FlashSaleStockCache stockCache, Clock clock) {
        this.activities = activities;
        this.allocations = allocations;
        this.userQuotas = userQuotas;
        this.products = products;
        this.orders = orders;
        this.audit = audit;
        this.metrics = metrics;
        this.stockCache = stockCache;
        this.clock = clock;
    }

    @Transactional
    public Activity create(long productId, String name, int discountBp, int quota,
                           int perUserLimit, LocalDateTime startsAt, LocalDateTime endsAt) {
        if (name == null || name.isBlank() || name.length() > 100) {
            throw new FlashSaleExceptions.InvalidActivityException("活动名不合法");
        }
        if (discountBp < 0 || discountBp > 10000) {
            throw new FlashSaleExceptions.InvalidActivityException("折扣需在 0-10000 bp");
        }
        if (quota <= 0 || perUserLimit <= 0) {
            throw new FlashSaleExceptions.InvalidActivityException("名额与限购必须为正");
        }
        if (startsAt == null || endsAt == null || !startsAt.isBefore(endsAt)) {
            throw new FlashSaleExceptions.InvalidActivityException("时间窗不合法");
        }
        if (products.findActive(productId) == null) {
            throw new FlashSaleExceptions.InvalidActivityException("商品不存在或已下架");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        String status = !startsAt.isAfter(now) && endsAt.isAfter(now) ? "ACTIVE" : "SCHEDULED";
        activities.insert(productId, name.trim(), discountBp, quota, perUserLimit, startsAt,
                endsAt, status, now);
        return activities.findById(activities.lastInsertId());
    }

    public List<Activity> listActive() {
        return activities.listActive(LocalDateTime.now(clock));
    }

    public Activity get(long id) {
        Activity activity = activities.findById(id);
        if (activity == null) {
            throw new FlashSaleExceptions.ActivityNotFoundException("活动不存在");
        }
        return activity;
    }

    @Transactional
    public Order purchase(long userId, long activityId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new FlashSaleExceptions.InvalidActivityException("缺少或非法的 Idempotency-Key");
        }
        Order existing = orders.findByUserAndKey(userId, idempotencyKey);
        if (existing != null) {
            return existing;
        }
        Activity activity = get(activityId);
        LocalDateTime now = LocalDateTime.now(clock);
        if (!"ACTIVE".equals(activity.status())
                || now.isBefore(activity.startsAt()) || !now.isBefore(activity.endsAt())) {
            throw new FlashSaleExceptions.ActivityNotActiveException("活动未开始或已结束");
        }
        FlashSaleStockCache.Reservation reservation = stockCache.reserve(activity, userId, now);
        if (reservation.decision() == FlashSaleStockCache.Decision.SOLD_OUT) {
            throw new FlashSaleExceptions.SoldOutException("已售罄");
        }
        if (reservation.decision() == FlashSaleStockCache.Decision.LIMIT_REACHED) {
            throw new FlashSaleExceptions.LimitReachedException("已达每人限购");
        }
        if (reservation.redisReserved()) {
            registerRollbackRelease(activityId, userId);
        }
        if (activities.trySell(activityId, now) == 0) {
            throw new FlashSaleExceptions.SoldOutException("已售罄");
        }
        if (!useUserQuota(activityId, userId, activity.perUserLimit(), now)) {
            throw new FlashSaleExceptions.LimitReachedException("已达每人限购");
        }
        Product product = products.findActive(activity.productId());
        if (product == null) {
            throw new OrderExceptions.ProductUnavailableException("商品不存在或已下架");
        }
        long unitPrice = Math.max(1, product.priceCents() * (10000 - activity.discountBp()) / 10000);
        Order order = orders.createAtPrice(userId, activity.productId(), 1, idempotencyKey, unitPrice);
        allocations.insert(activityId, userId, order.id(), now);
        metrics.counter("flashsale_allocated_total").increment();
        audit.append("USER", userId, "FLASHSALE_PURCHASE", "order", order.id(),
                "{\"activityId\":" + activityId + "}");
        return order;
    }

    private void registerRollbackRelease(long activityId, long userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    stockCache.release(activityId, userId);
                }
            }
        });
    }

    private boolean useUserQuota(long activityId, long userId, int limit, LocalDateTime now) {
        if (userQuotas.incrementIfBelow(activityId, userId, limit, now) > 0) {
            return true;
        }
        try {
            userQuotas.insertInitial(activityId, userId, limit, now);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException raced) {
            return userQuotas.incrementIfBelow(activityId, userId, limit, now) > 0;
        }
    }

    @Transactional
    public int activateDue() {
        return activities.activateDue(LocalDateTime.now(clock));
    }

    @Transactional
    public int endDue() {
        return activities.endDue(LocalDateTime.now(clock));
    }

    public Allocation allocationForOrder(long orderId) {
        return allocations.findByOrderId(orderId);
    }
}
