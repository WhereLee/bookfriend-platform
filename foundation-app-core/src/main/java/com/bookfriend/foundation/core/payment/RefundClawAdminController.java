package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.ApiError;
import com.bookfriend.foundation.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/refund-claw")
public class RefundClawAdminController {

    private final RefundClawAdjustmentService adjustments;

    public RefundClawAdminController(RefundClawAdjustmentService adjustments) {
        this.adjustments = adjustments;
    }

    @GetMapping("/differences")
    public RefundClawAdjustmentService.Differences differences() {
        return adjustments.differences();
    }

    @PostMapping("/adjustments/dry-run")
    public RefundClawAdjustmentService.AdjustmentPlan dryRun(
            @RequestBody AdjustmentRequest request) {
        return adjustments.dryRun(request.batchKey(), request.orderIds());
    }

    @PostMapping("/adjustments")
    public RefundClawAdjustmentService.ApplyResult apply(@RequestBody AdjustmentRequest request) {
        return adjustments.apply(request.batchKey(), request.orderIds());
    }

    @GetMapping("/adjustments")
    public List<RefundClawAdjustmentService.AdjustmentRow> adjustments(
            @RequestParam(required = false) String batchKey) {
        return adjustments.listAdjustments(batchKey);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiError badRequest(IllegalArgumentException error, HttpServletRequest request) {
        return new ApiError(ErrorCode.BAD_REQUEST.name(), "调账请求不合法", error.getMessage(),
                request.getHeader("X-Request-Id"));
    }

    @ExceptionHandler(RefundClawAdjustmentService.BatchConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiError batchConflict(RefundClawAdjustmentService.BatchConflictException error,
                                  HttpServletRequest request) {
        return new ApiError(ErrorCode.STATE_CONFLICT.name(), "调账批次冲突", error.getMessage(),
                request.getHeader("X-Request-Id"));
    }

    public record AdjustmentRequest(String batchKey, List<Long> orderIds) {
    }
}
