package com.bookfriend.foundation.flashsale.service;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.domain.ActivityStats;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class FlashSaleService {

    private static final int MAX_PAYMENT_TIMEOUT_MINUTES = 1440;

    private final ActivityMapper activities;
    private final AllocationMapper allocations;
    private final UserQuotaMapper userQuotas;
    private final ProductService products;
    private final OrderService orders;
    private final AuditService audit;
    private final MeterRegistry metrics;
    private final FlashSaleStockCache stockCache;
    private final Clock clock;
    private final int defaultPaymentTimeoutMinutes;

    public FlashSaleService(ActivityMapper activities, AllocationMapper allocations,
                            UserQuotaMapper userQuotas, ProductService products,
                            OrderService orders, AuditService audit, MeterRegistry metrics,
                            FlashSaleStockCache stockCache, Clock clock,
                            @Value("${bookfriend.flashsale.payment-timeout-minutes:5}")
                            int defaultPaymentTimeoutMinutes) {
        this.activities = activities;
        this.allocations = allocations;
        this.userQuotas = userQuotas;
        this.products = products;
        this.orders = orders;
        this.audit = audit;
        this.metrics = metrics;
        this.stockCache = stockCache;
        this.clock = clock;
        this.defaultPaymentTimeoutMinutes = defaultPaymentTimeoutMinutes;
    }

    @Transactional
    public Activity create(long productId, String name, int discountBp, int quota,
                           int perUserLimit, LocalDateTime startsAt, LocalDateTime endsAt) {
        return create(productId, name, discountBp, quota, perUserLimit, startsAt, endsAt, null);
    }

    @Transactional
    public Activity create(long productId, String name, int discountBp, int quota,
                           int perUserLimit, LocalDateTime startsAt, LocalDateTime endsAt,
                           Integer paymentTimeoutMinutes) {
        if (name == null || name.isBlank() || name.length() > 100) {
            throw new FlashSaleExceptions.InvalidActivityException("活动名不合法");
        }
        if (discountBp < 0 || discountBp > 10000) {
            throw new FlashSaleExceptions.InvalidActivityException("折扣需在 0-10000 bp");
        }
        if (quota <= 0 || perUserLimit <= 0) {
            throw new FlashSaleExceptions.InvalidActivityException("名额与限购必须为正");
        }
        int timeoutMinutes = paymentTimeoutMinutes == null
                ? defaultPaymentTimeoutMinutes : paymentTimeoutMinutes;
        if (timeoutMinutes < 1 || timeoutMinutes > MAX_PAYMENT_TIMEOUT_MINUTES) {
            throw new FlashSaleExceptions.InvalidActivityException("支付超时时间需在 1-1440 分钟");
        }
        if (startsAt == null || endsAt == null || !startsAt.isBefore(endsAt)) {
            throw new FlashSaleExceptions.InvalidActivityException("时间窗不合法");
        }
        if (products.findActive(productId) == null) {
            throw new FlashSaleExceptions.InvalidActivityException("商品不存在或已下架");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (!endsAt.isAfter(now)) {
            throw new FlashSaleExceptions.InvalidActivityException("活动结束时间必须晚于当前时间");
        }
        String status = startsAt.isAfter(now) ? "SCHEDULED" : "ACTIVE";
        activities.insert(productId, name.trim(), discountBp, quota, perUserLimit, timeoutMinutes,
                startsAt, endsAt, status, now);
        return activities.findById(activities.lastInsertId());
    }

    public List<Activity> listActive() {
        return activities.listActive(LocalDateTime.now(clock));
    }

    public List<Activity> listAll() {
        return activities.listAll();
    }

    public Activity get(long id) {
        Activity activity = activities.findById(id);
        if (activity == null) {
            throw new FlashSaleExceptions.ActivityNotFoundException("活动不存在");
        }
        return activity;
    }

    public ActivityStats stats(long id) {
        Activity activity = get(id);
        return stats(activity, LocalDateTime.now(clock));
    }

    public List<ActivityStats> listActiveStats() {
        LocalDateTime now = LocalDateTime.now(clock);
        return activities.listActive(now).stream().map(activity -> stats(activity, now)).toList();
    }

    public List<ActivityStats> listAllStats() {
        LocalDateTime now = LocalDateTime.now(clock);
        return activities.listAll().stream().map(activity -> stats(activity, now)).toList();
    }

    public FlashSaleStockCache.ReconcileResult reconcileActivity(long id) {
        return stockCache.reconcile(get(id), LocalDateTime.now(clock));
    }

    public ActivityStats rebuildActivityCache(long id) {
        Activity activity = get(id);
        LocalDateTime now = LocalDateTime.now(clock);
        stockCache.rebuild(activity, now);
        return stats(activity, now);
    }

    @Transactional
    public ActivityStats updateActivity(long id, String name, Integer discountBp, Integer quota,
                                        Integer perUserLimit, Integer paymentTimeoutMinutes,
                                        LocalDateTime startsAt, LocalDateTime endsAt) {
        if (name == null && discountBp == null && quota == null && perUserLimit == null
                && paymentTimeoutMinutes == null && startsAt == null && endsAt == null) {
            throw new FlashSaleExceptions.InvalidActivityException("没有可更新字段");
        }
        Activity current = get(id);
        if ("ENDED".equals(current.status())) {
            throw new FlashSaleExceptions.InvalidActivityException("已结束活动不可编辑");
        }
        String nextName = name == null ? current.name() : name.trim();
        if (nextName.isBlank() || nextName.length() > 100) {
            throw new FlashSaleExceptions.InvalidActivityException("活动名不合法");
        }
        int nextDiscount = discountBp == null ? current.discountBp() : discountBp;
        if (nextDiscount < 0 || nextDiscount > 10000) {
            throw new FlashSaleExceptions.InvalidActivityException("折扣需在 0-10000 bp");
        }
        int nextQuota = quota == null ? current.quota() : quota;
        if (nextQuota < current.sold() || nextQuota <= 0) {
            throw new FlashSaleExceptions.InvalidActivityException("名额不能低于已售数量");
        }
        int nextLimit = perUserLimit == null ? current.perUserLimit() : perUserLimit;
        if (nextLimit <= 0) {
            throw new FlashSaleExceptions.InvalidActivityException("限购必须为正");
        }
        int nextTimeout = paymentTimeoutMinutes == null ? current.paymentTimeoutMinutes()
                : paymentTimeoutMinutes;
        if (nextTimeout < 1 || nextTimeout > MAX_PAYMENT_TIMEOUT_MINUTES) {
            throw new FlashSaleExceptions.InvalidActivityException("支付超时时间需在 1-1440 分钟");
        }
        LocalDateTime nextStart = startsAt == null ? current.startsAt() : startsAt;
        LocalDateTime nextEnd = endsAt == null ? current.endsAt() : endsAt;
        if (nextStart == null || nextEnd == null || !nextStart.isBefore(nextEnd)) {
            throw new FlashSaleExceptions.InvalidActivityException("时间窗不合法");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (!nextEnd.isAfter(now)) {
            throw new FlashSaleExceptions.InvalidActivityException("活动结束时间必须晚于当前时间");
        }
        if (activities.update(id, nextName, nextDiscount, nextQuota, nextLimit, nextTimeout,
                nextStart, nextEnd, now) == 0) {
            throw new FlashSaleExceptions.InvalidActivityException("活动状态或名额不允许修改");
        }
        Activity updated = get(id);
        if ("ACTIVE".equals(updated.status())) {
            stockCache.rebuild(updated, now);
        } else {
            stockCache.evictActivity(id);
            stockCache.warmUp(updated, now);
        }
        audit.append("ADMIN", 0, "FLASHSALE_UPDATE", "flashsale", id,
                "{\"quota\":" + nextQuota + ",\"discountBp\":" + nextDiscount + "}");
        return stats(updated, now);
    }

    @Transactional
    public ActivityStats endActivity(long id) {
        Activity current = get(id);
        LocalDateTime now = LocalDateTime.now(clock);
        if (!"ENDED".equals(current.status())) {
            if (activities.endById(id, now) == 0) {
                throw new FlashSaleExceptions.InvalidActivityException("活动结束失败");
            }
            afterCommit(() -> stockCache.evictActivity(id));
            audit.append("ADMIN", 0, "FLASHSALE_END", "flashsale", id, "{}");
        }
        return stats(get(id), now);
    }

    public int reconcileActive() {
        LocalDateTime now = LocalDateTime.now(clock);
        int repaired = 0;
        for (Activity activity : activities.listActive(now)) {
            if (stockCache.reconcile(activity, now).repaired()) {
                repaired++;
            }
        }
        return repaired;
    }

    private ActivityStats stats(Activity activity, LocalDateTime now) {
        Integer cachedStock = stockCache.readStock(activity.id());
        int dbRemaining = Math.max(0, activity.quota() - activity.sold());
        int remaining = cachedStock == null ? dbRemaining
                : Math.min(activity.quota(), Math.max(0, cachedStock));
        String effectiveStatus;
        if ("ENDED".equals(activity.status()) || !now.isBefore(activity.endsAt())) {
            effectiveStatus = "ENDED";
        } else if (activity.sold() >= activity.quota()) {
            effectiveStatus = "SOLD_OUT";
        } else if (!"ACTIVE".equals(activity.status()) || now.isBefore(activity.startsAt())) {
            effectiveStatus = "UPCOMING";
        } else {
            effectiveStatus = "ACTIVE";
        }
        int progressBp = activity.quota() <= 0 ? 10_000
                : Math.min(10_000, (int) ((long) activity.sold() * 10_000 / activity.quota()));
        return new ActivityStats(activity, remaining, effectiveStatus, progressBp,
                allocations.countActiveByActivity(activity.id()),
                allocations.countReleasedByActivity(activity.id()),
                allocations.countReleasedByReason(activity.id(), "TIMEOUT"));
    }

    @Transactional
    public Order purchase(long userId, long activityId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            throw new FlashSaleExceptions.InvalidActivityException("缺少或非法的 Idempotency-Key");
        }
        Order existing = orders.findByUserAndKey(userId, idempotencyKey);
        if (existing != null) {
            Allocation allocation = allocations.findByOrderId(existing.id());
            if (allocation == null || allocation.activityId() != activityId) {
                throw new OrderExceptions.OrderStateConflictException("幂等键已用于其他订单");
            }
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
        LocalDateTime expiresAt = now.plusMinutes(activity.paymentTimeoutMinutes());
        Order order = orders.createAtPrice(userId, activity.productId(), 1, idempotencyKey,
                unitPrice, expiresAt);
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
        LocalDateTime now = LocalDateTime.now(clock);
        List<Activity> due = activities.findDueToActivate(now);
        int updated = activities.activateDue(now);
        if (updated > 0) {
            afterCommit(() -> due.forEach(activity -> stockCache.warmUp(activity, now)));
        }
        return updated;
    }

    @Transactional
    public int endDue() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Activity> due = activities.findDueToEnd(now);
        int updated = activities.endDue(now);
        if (updated > 0) {
            afterCommit(() -> due.forEach(activity -> stockCache.evictActivity(activity.id())));
        }
        return updated;
    }

    public Allocation allocationForOrder(long orderId) {
        return allocations.findByOrderId(orderId);
    }

    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
