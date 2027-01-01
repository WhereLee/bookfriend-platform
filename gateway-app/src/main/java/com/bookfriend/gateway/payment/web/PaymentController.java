package com.bookfriend.gateway.payment.web;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.payment.service.PaymentOrderService;
import com.bookfriend.gateway.payment.service.RefundService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reader-facing payment APIs: product catalog, order creation, order reads and refunds. */
@RestController
@RequestMapping("/api/payment")
@Tag(name = "Payment", description = "支付商品、下单与读者退款")
public class PaymentController {

    private final PaymentOrderService orderService;
    private final RefundService refundService;

    public PaymentController(PaymentOrderService orderService, RefundService refundService) {
        this.orderService = orderService;
        this.refundService = refundService;
    }

    @GetMapping("/products")
    public ProductList products() {
        return new ProductList(orderService.listProducts());
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentOrderService.OrderView createOrder(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少 Idempotency-Key 请求头");
        }
        return orderService.createOrder(principal.userId(), request.productCode(), idempotencyKey.trim());
    }

    @GetMapping("/orders")
    public OrderList listOrders(@AuthenticationPrincipal AuthPrincipal principal) {
        return new OrderList(orderService.listOrders(principal.userId()));
    }

    @GetMapping("/orders/{orderNo}")
    public PaymentOrderService.OrderView getOrder(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String orderNo) {
        return orderService.getOrder(principal.userId(), orderNo);
    }

    @PostMapping("/orders/{orderNo}/refunds")
    @ResponseStatus(HttpStatus.CREATED)
    public RefundService.RefundView applyRefund(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String orderNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) RefundRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少 Idempotency-Key 请求头");
        }
        String reason = request == null ? null : request.reason();
        Long amountFen = request == null ? null : request.amountFen();
        return refundService.apply(principal.userId(), orderNo, amountFen, reason, idempotencyKey.trim());
    }

    @GetMapping("/refunds/{refundNo}")
    public RefundService.RefundView getRefund(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String refundNo) {
        return refundService.getRefund(principal.userId(), refundNo);
    }

    public record ProductList(List<PaymentOrderService.ProductView> products) {}

    public record OrderList(List<PaymentOrderService.OrderView> orders) {}

    public record CreateOrderRequest(
            @NotBlank @Size(max = 64) String productCode) {}

    public record RefundRequest(
            @Size(max = 255) String reason,
            @jakarta.validation.constraints.Min(1) Long amountFen) {}
}
