package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.aop.Idempotent;
import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.payment.channel.PaymentChannel;
import com.bookfriend.gateway.payment.channel.PaymentChannelException;
import com.bookfriend.gateway.payment.channel.PaymentChannelRegistry;
import com.bookfriend.gateway.payment.channel.VirtualPayChannel;
import com.bookfriend.gateway.payment.config.PaymentProperties;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Payment order use cases: catalog, idempotent order creation with prepay, owner-scoped reads. */
@Service
public class PaymentOrderService {

    private static final Logger log = LoggerFactory.getLogger(PaymentOrderService.class);
    private static final String STATUS_CREATED = "CREATED";
    private static final String TYPE_PLAN = "PLAN";
    private static final String TYPE_PACK = "PACK";
    private static final int LIST_LIMIT = 50;

    private final PaymentOrderMapper orderMapper;
    private final PlanMapper planMapper;
    private final CreditPackMapper creditPackMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final PaymentChannelRegistry channelRegistry;
    private final PaymentProperties properties;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public PaymentOrderService(
            PaymentOrderMapper orderMapper,
            PlanMapper planMapper,
            CreditPackMapper creditPackMapper,
            SubscriptionMapper subscriptionMapper,
            PaymentChannelRegistry channelRegistry,
            PaymentProperties properties,
            GatewayMetrics metrics,
            Clock clock) {
        this.orderMapper = orderMapper;
        this.planMapper = planMapper;
        this.creditPackMapper = creditPackMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.channelRegistry = channelRegistry;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    public List<ProductView> listProducts() {
        List<ProductView> products = new ArrayList<>();
        for (PlanRow plan : planMapper.selectActiveAll()) {
            products.add(new ProductView(
                    TYPE_PLAN,
                    plan.getCode(),
                    plan.getName(),
                    plan.getPriceCents(),
                    plan.getIncludedMicros(),
                    plan.getPeriodDays()));
        }
        for (CreditPackRow pack : creditPackMapper.selectActiveAll()) {
            products.add(new ProductView(
                    TYPE_PACK, pack.getCode(), pack.getName(), pack.getPriceCents(), pack.getIncludedMicros(), null));
        }
        return products;
    }

    /**
     * Creates a CREATED order priced from the server catalog and immediately calls channel prepay.
     * When the channel is unavailable the order stays CREATED (returned 503) and is repaired later
     * with the same {@code outTradeNo}; the idempotency key makes client retries safe.
     */
    @Idempotent(scope = "payment_order", key = "#idempotencyKey")
    public OrderView createOrder(long userId, String productCode, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少 Idempotency-Key 请求头");
        }
        if (idempotencyKey.length() > 128) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "Idempotency-Key 过长");
        }
        ResolvedProduct product = resolveProduct(productCode);
        if (TYPE_PLAN.equals(product.productType())
                && subscriptionMapper.selectActiveByUserId(userId, clock.instant()) != null) {
            throw new ApiException(ErrorCode.CONFLICT, "已有生效中的订阅套餐");
        }
        Instant now = clock.instant();
        String keyHash = Tokens.sha256Hex(idempotencyKey);
        PaymentOrderRow order = orderMapper.selectLatestByIdempotencyKey(userId, keyHash);
        if (order != null && !STATUS_CREATED.equals(order.getStatus())) {
            return view(order);
        }
        if (order == null) {
            String orderNo = "bfpay_" + Tokens.randomHex(13);
            order = new PaymentOrderRow();
            order.setOrderNo(orderNo);
            order.setUserId(userId);
            order.setProductType(product.productType());
            order.setPurpose("PURCHASE");
            order.setProductCode(product.code());
            order.setAmountFen(product.priceCents());
            order.setIncludedMicros(product.includedMicros());
            order.setStatus(STATUS_CREATED);
            order.setChannel(properties.getChannel());
            order.setExpireAt(now.plusSeconds(properties.getOrderExpireSeconds()));
            order.setIdempotencyKey(keyHash);
            order.setCreatedAt(now);
            order.setUpdatedAt(now);
            orderMapper.insert(order);
            metrics.paymentOrder(STATUS_CREATED);
        }
        String orderNo = order.getOrderNo();

        PaymentChannel channel = channelRegistry.current();
        try {
            PaymentChannel.PrepayResult prepay = channel.prepay(new PaymentChannel.PrepayCommand(
                    orderNo,
                    order.getAmountFen(),
                    "BookFriend " + product.name(),
                    properties.getPublicBaseUrl() + VirtualPayChannel.WEBHOOK_PATH,
                    order.getExpireAt(),
                    TYPE_PLAN.equals(order.getProductType()) ? Long.toString(userId) : null));
            orderMapper.markPaying(orderNo, prepay.channelTradeNo(), prepay.payUrl(), now);
            metrics.paymentOrder("PAYING");
            log.info(
                    "payment order created",
                    StructuredArguments.kv("event", "payment_order_created"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("orderNo", orderNo),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("productCode", product.code()),
                    StructuredArguments.kv("amountFen", order.getAmountFen()),
                    StructuredArguments.kv("channelTradeNo", prepay.channelTradeNo()));
        } catch (PaymentChannelException e) {
            if (e.unavailable()) {
                metrics.paymentOrder("CHANNEL_UNAVAILABLE");
                log.warn(
                        "payment prepay failed; order stays CREATED for repair",
                        StructuredArguments.kv("event", "payment_prepay_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("orderNo", orderNo),
                        StructuredArguments.kv("userId", userId),
                        StructuredArguments.kv("reason", e.code()));
                throw new ApiException(ErrorCode.PAYMENT_CHANNEL_UNAVAILABLE);
            }
            log.warn(
                    "payment prepay rejected by channel",
                    StructuredArguments.kv("event", "payment_prepay_rejected"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("orderNo", orderNo),
                    StructuredArguments.kv("reason", e.code()));
            throw new ApiException(ErrorCode.PAYMENT_CHANNEL_ERROR, e.getMessage());
        }
        return view(orderMapper.selectByOrderNo(orderNo));
    }

    public OrderView getOrder(long userId, String orderNo) {
        PaymentOrderRow order = orderMapper.selectByOrderNo(orderNo);
        if (order == null || order.getUserId() != userId) {
            throw new ApiException(ErrorCode.PAYMENT_ORDER_NOT_FOUND);
        }
        return view(order);
    }

    public List<OrderView> listOrders(long userId) {
        return orderMapper.selectByUser(userId, LIST_LIMIT).stream()
                .map(PaymentOrderService::view)
                .toList();
    }

    private ResolvedProduct resolveProduct(String productCode) {
        if (productCode == null || productCode.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "productCode 不能为空");
        }
        PlanRow plan = planMapper.selectByCode(productCode);
        if (plan != null && "ACTIVE".equals(plan.getStatus())) {
            return new ResolvedProduct(
                    TYPE_PLAN, plan.getCode(), plan.getName(), plan.getPriceCents(), plan.getIncludedMicros());
        }
        CreditPackRow pack = creditPackMapper.selectByCode(productCode);
        if (pack != null && "ACTIVE".equals(pack.getStatus())) {
            return new ResolvedProduct(
                    TYPE_PACK, pack.getCode(), pack.getName(), pack.getPriceCents(), pack.getIncludedMicros());
        }
        throw new ApiException(ErrorCode.PAYMENT_PRODUCT_NOT_FOUND);
    }

    private static OrderView view(PaymentOrderRow order) {
        if (order == null) {
            return null;
        }
        return new OrderView(
                order.getOrderNo(),
                order.getProductType(),
                order.getProductCode(),
                order.getAmountFen(),
                order.getIncludedMicros(),
                order.getStatus(),
                order.getPayUrl(),
                order.getExpireAt(),
                order.getPaidAt(),
                order.getCreatedAt());
    }

    private record ResolvedProduct(
            String productType, String code, String name, long priceCents, long includedMicros) {}

    /** Catalog item offered by {@code GET /api/payment/products}. */
    public record ProductView(
            String productType, String code, String name, long priceCents, long includedMicros, Integer periodDays) {}

    /** Order snapshot exposed to the owning reader. */
    public record OrderView(
            String orderNo,
            String productType,
            String productCode,
            long amountFen,
            long includedMicros,
            String status,
            String payUrl,
            Instant expireAt,
            Instant paidAt,
            Instant createdAt) {}
}
