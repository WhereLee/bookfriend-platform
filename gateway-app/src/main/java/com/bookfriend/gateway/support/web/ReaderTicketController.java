package com.bookfriend.gateway.support.web;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportTicketAttachmentService;
import com.bookfriend.gateway.support.service.SupportTicketService;
import com.bookfriend.gateway.support.service.SupportTimelineService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Reader dispute tickets: open a ticket, list own tickets, read thread, append a reply. */
@RestController
@RequestMapping("/api/me/tickets")
@Tag(name = "Reader Tickets", description = "读者扣费争议工单：提交、查看、追加回复")
public class ReaderTicketController {

    private final SupportTicketService ticketService;
    private final SupportTicketAttachmentService attachmentService;
    private final SupportTimelineService timelineService;

    public ReaderTicketController(
            SupportTicketService ticketService,
            SupportTicketAttachmentService attachmentService,
            SupportTimelineService timelineService) {
        this.ticketService = ticketService;
        this.attachmentService = attachmentService;
        this.timelineService = timelineService;
    }

    @GetMapping("/{ticketNo}/timeline")
    @Operation(summary = "读者可见的处理时间线（提交/补充/工作人员回复/结论/结案/评价；不暴露内部派发与分诊）")
    public SupportTimelineService.TimelinePage timeline(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return timelineService.forReader(principal.userId(), ticketNo, cursor, limit);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "提交争议工单（可关联本条请求编号与/或订单号）")
    public SupportTicketService.ReaderTicketView create(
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
    public SupportTicketService.ReaderTicketPage list(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return ticketService.listForReader(principal.userId(), beforeId, limit);
    }

    @GetMapping("/{ticketNo}")
    @Operation(summary = "工单详情与完整对话（仅本人）")
    public SupportTicketService.ReaderTicketView detail(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.detailForReader(principal.userId(), ticketNo);
    }

    @PostMapping("/{ticketNo}/messages")
    @Operation(summary = "追加回复；已解决的工单会因读者继续追问而重新打开")
    public SupportTicketService.ReaderTicketView reply(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody TicketMessageRequest request) {
        return ticketService.replyAsReader(principal.userId(), ticketNo, request.body());
    }

    @PostMapping(value = "/{ticketNo}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "上传证据附件（PNG / JPEG / WebP / PDF / 纯文本，≤2 MB，每个工单最多 5 个）")
    public SupportTicketService.AttachmentMeta uploadAttachment(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @RequestPart("file") MultipartFile file)
            throws IOException {
        return attachmentService.addAsReader(
                principal.userId(), ticketNo, file.getOriginalFilename(), file.getContentType(), file.getBytes());
    }

    @GetMapping("/{ticketNo}/attachments/{attachmentId}")
    @Operation(summary = "下载自己工单的附件（仅本人；nosniff + attachment 处置）")
    public ResponseEntity<ByteArrayResource> downloadAttachment(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @PathVariable long attachmentId) {
        return AttachmentResponse.of(attachmentService.contentForReader(principal.userId(), ticketNo, attachmentId));
    }

    @PostMapping("/{ticketNo}/satisfaction")
    @Operation(summary = "评价已解决/已结案的工单（满意 1 / 不满意 0，仅一次）")
    public SupportTicketService.ReaderTicketView rate(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody SatisfactionRequest request) {
        return ticketService.rate(principal.userId(), ticketNo, request.satisfied(), request.note());
    }

    public record SatisfactionRequest(
            @jakarta.validation.constraints.NotNull Boolean satisfied,
            @Size(max = 500) String note) {}

    public record CreateTicketRequest(
            @NotBlank @Size(max = 16) String category,
            @NotBlank @Size(max = 120) String subject,
            @NotBlank @Size(max = 2000) String description,
            @Size(max = 80) String requestId,
            @Size(max = 64) String orderNo) {}

    public record TicketMessageRequest(
            @NotBlank @Size(max = 2000) String body) {}
}
