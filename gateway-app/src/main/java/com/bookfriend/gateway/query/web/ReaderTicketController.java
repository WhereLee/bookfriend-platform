package com.bookfriend.gateway.query.web;

import com.bookfriend.gateway.auth.model.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportTicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reader dispute tickets: open a ticket, list own tickets, read thread, append a reply. */
@RestController
@RequestMapping("/api/me/tickets")
@Tag(name = "Reader Tickets", description = "读者扣费争议工单：提交、查看、追加回复")
public class ReaderTicketController {

    private final SupportTicketService ticketService;

    public ReaderTicketController(SupportTicketService ticketService) {
        this.ticketService = ticketService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "提交争议工单（可关联本条请求编号与/或订单号）")
    public SupportTicketService.TicketView create(
            @AuthenticationPrincipal AuthPrincipal principal, @Valid @RequestBody CreateTicketRequest request) {
        return ticketService.create(
                principal.userId(),
                request.category(),
                request.subject(),
                request.description(),
                request.requestId(),
                request.orderNo());
    }

    @GetMapping
    @Operation(summary = "我的工单列表（keyset 分页，按最新在前）")
    public SupportTicketService.TicketPage list(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return ticketService.listForReader(principal.userId(), beforeId, limit);
    }

    @GetMapping("/{ticketNo}")
    @Operation(summary = "工单详情与完整对话（仅本人）")
    public SupportTicketService.TicketView detail(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.detailForReader(principal.userId(), ticketNo);
    }

    @PostMapping("/{ticketNo}/messages")
    @Operation(summary = "追加回复；已解决的工单会因读者继续追问而重新打开")
    public SupportTicketService.TicketView reply(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody TicketMessageRequest request) {
        return ticketService.replyAsReader(principal.userId(), ticketNo, request.body());
    }

    public record CreateTicketRequest(
            @NotBlank @Size(max = 16) String category,
            @NotBlank @Size(max = 120) String subject,
            @NotBlank @Size(max = 2000) String description,
            @Size(max = 80) String requestId,
            @Size(max = 64) String orderNo) {}

    public record TicketMessageRequest(
            @NotBlank @Size(max = 2000) String body) {}
}
