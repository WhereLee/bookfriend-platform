package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.ApiError;
import com.bookfriend.foundation.common.ErrorCode;
import com.bookfriend.foundation.core.recon.MockPayReconReport;
import com.bookfriend.foundation.core.recon.MockPayReconSummary;
import com.bookfriend.foundation.core.recon.MockPayReconciliationService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/payments/mockpay-recon")
public class MockPayReconAdminController {

    private final MockPayReconciliationService recon;

    public MockPayReconAdminController(MockPayReconciliationService recon) {
        this.recon = recon;
    }

    @PostMapping("/run")
    public MockPayReconReport run(@RequestParam(required = false) String scope,
                                  @RequestBody(required = false) RunRequest body) {
        String requested = scope != null && !scope.isBlank() ? scope
                : body == null ? null : body.scope();
        return recon.run(requested);
    }

    @GetMapping("/latest")
    public MockPayReconReport latest() {
        MockPayReconReport report = recon.latestReport();
        if (report == null) {
            throw new MockPayReconReportNotFoundException("暂无渠道对账报告");
        }
        return report;
    }

    @GetMapping("/reports/{id}")
    public MockPayReconReport report(@PathVariable long id) {
        MockPayReconReport report = recon.report(id);
        if (report == null) {
            throw new MockPayReconReportNotFoundException("渠道对账报告不存在: " + id);
        }
        return report;
    }

    @GetMapping("/reports")
    public ReportList reports(@RequestParam(defaultValue = "20") int limit) {
        int safeLimit = Math.min(100, Math.max(1, limit));
        List<MockPayReconSummary> items = recon.reports(safeLimit);
        return new ReportList(items, safeLimit);
    }

    @ExceptionHandler(MockPayReconReportNotFoundException.class)
    public ResponseEntity<ApiError> reportNotFound(MockPayReconReportNotFoundException error,
                                                   HttpServletRequest request) {
        String requestId = request.getHeader("X-Request-Id");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ApiError(
                ErrorCode.NOT_FOUND.name(), "渠道对账报告不存在", error.getMessage(), requestId));
    }

    public record RunRequest(String scope) {
    }

    public record ReportList(List<MockPayReconSummary> items, int limit) {
    }

    public static class MockPayReconReportNotFoundException extends RuntimeException {

        public MockPayReconReportNotFoundException(String message) {
            super(message);
        }
    }
}
