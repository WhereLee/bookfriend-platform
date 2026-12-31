package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.auth.model.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportTicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Ops desk queue for reader dispute tickets; claim/reply/resolve/close are all audited. */
@RestController
@RequestMapping("/api/ops/tickets")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Tickets", description = "运营工单队列：查询、认领、回复、解决、结案（全部写审计）")
public class OpsTicketController {

    private final SupportTicketService ticketService;

    public OpsTicketController(SupportTicketService ticketService) {
        this.ticketService = ticketService;
    }

    @GetMapping
    @Operation(summary = "工单队列（可按状态过滤，keyset 分页）")
    public SupportTicketService.TicketPage list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return ticketService.listForOps(status, beforeId, limit);
    }

    @GetMapping("/{ticketNo}")
    @Operation(summary = "工单详情（含读者邮箱与完整对话）")
    public SupportTicketService.TicketView detail(@PathVariable String ticketNo) {
        return ticketService.detailForOps(ticketNo);
    }

    @PostMapping("/{ticketNo}/claim")
    @Operation(summary = "认领工单（幂等；已被他人认领返回 409）")
    public SupportTicketService.TicketView claim(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.claim(principal.userId(), ticketNo);
    }

    @PostMapping("/{ticketNo}/messages")
    @Operation(summary = "运营回复（未认领时自动认领；同时通知读者）")
    public SupportTicketService.TicketView reply(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody OpsReplyRequest request) {
        return ticketService.replyAsOps(principal.userId(), ticketNo, request.body());
    }

    @PostMapping("/{ticketNo}/resolve")
    @Operation(summary = "解决工单：结论 + 说明（通知读者；退款/调账仍走各自审计接口）")
    public SupportTicketService.TicketView resolve(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody ResolveRequest request) {
        return ticketService.resolve(principal.userId(), ticketNo, request.resolution(), request.note());
    }

    @PostMapping("/{ticketNo}/close")
    @Operation(summary = "结案（仅已解决的工单可结案，之后读者需新开工单）")
    public SupportTicketService.TicketView close(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.close(principal.userId(), ticketNo);
    }

    public record OpsReplyRequest(
            @NotBlank @Size(max = 2000) String body) {}

    public record ResolveRequest(
            @NotBlank @Size(max = 16) String resolution,
            @NotBlank @Size(max = 500) String note) {}
}
