package com.bookfriend.gateway.query.web;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.query.service.ReaderQueryService;
import com.bookfriend.gateway.query.service.UsageSummaryService;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reader-scoped query APIs: wallet snapshot, ledger/usage pages with CSV export, notification inbox. */
@RestController
@RequestMapping("/api")
@Tag(name = "Reader Queries", description = "读者钱包/账本/用量/通知查询与 CSV 导出")
public class ReaderQueryController {

    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final ReaderQueryService queryService;
    private final UsageSummaryService usageSummaryService;

    public ReaderQueryController(ReaderQueryService queryService, UsageSummaryService usageSummaryService) {
        this.queryService = queryService;
        this.usageSummaryService = usageSummaryService;
    }

    @GetMapping("/wallet")
    public ReaderQueryService.WalletView wallet(@AuthenticationPrincipal AuthPrincipal principal) {
        return queryService.wallet(principal.userId());
    }

    @GetMapping("/wallet/ledger")
    public ReaderQueryService.LedgerPage ledger(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.ledger(principal.userId(), beforeId, limit);
    }

    @GetMapping(value = "/wallet/ledger.csv", produces = "text/csv")
    public ResponseEntity<String> ledgerCsv(@AuthenticationPrincipal AuthPrincipal principal) {
        return csv("wallet-ledger.csv", queryService.ledgerCsv(principal.userId()));
    }

    @GetMapping("/usage/requests")
    public ReaderQueryService.UsagePage usage(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.usage(principal.userId(), beforeId, limit);
    }

    @GetMapping("/usage/requests/{requestId}")
    public ReaderQueryService.UsageDetailView usageDetail(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String requestId) {
        return queryService.usageDetail(principal.userId(), requestId);
    }

    @GetMapping("/usage/summary")
    public UsageSummaryService.UsageSummaryView usageSummary(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return usageSummaryService.summary(principal.userId(), from, to);
    }

    @GetMapping(value = "/usage/requests.csv", produces = "text/csv")
    public ResponseEntity<String> usageCsv(@AuthenticationPrincipal AuthPrincipal principal) {
        return csv("usage-requests.csv", queryService.usageCsv(principal.userId()));
    }

    @GetMapping("/notifications")
    public ReaderQueryService.NotificationPage notifications(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false, defaultValue = "false") boolean unreadOnly) {
        return queryService.notifications(principal.userId(), beforeId, limit, unreadOnly);
    }

    @PostMapping("/notifications/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(@AuthenticationPrincipal AuthPrincipal principal, @PathVariable long id) {
        queryService.markRead(principal.userId(), id);
    }

    @PostMapping("/notifications/read-all")
    public Map<String, Object> markAllRead(@AuthenticationPrincipal AuthPrincipal principal) {
        return Map.of("updated", queryService.markAllRead(principal.userId()));
    }

    private static ResponseEntity<String> csv(String filename, String body) {
        return ResponseEntity.ok()
                .contentType(TEXT_CSV_UTF8)
                .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                .body(body);
    }
}
