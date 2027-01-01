package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportAssistantService;
import com.bookfriend.gateway.support.service.SupportEvidenceService;
import com.bookfriend.gateway.support.service.SupportTicketAttachmentService;
import com.bookfriend.gateway.support.service.SupportTicketService;
import com.bookfriend.gateway.support.service.SupportTimelineService;
import com.bookfriend.gateway.support.web.AttachmentResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.List;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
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

/**
 * Ops desk queue for reader dispute tickets: claim/reply/resolve/close/refund/dispatch and the
 * deterministic intelligence endpoints (evidence pack, retriage, assistant suggestions). Every
 * state-changing call is audited; assistant calls never change ticket state or send replies.
 */
@RestController
@RequestMapping("/api/ops/tickets")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Tickets", description = "运营工单队列：查询、分派、认领、回复、解决、结案、证据与助手")
public class OpsTicketController {

    private final SupportTicketService ticketService;
    private final SupportTicketAttachmentService attachmentService;
    private final SupportEvidenceService evidenceService;
    private final SupportAssistantService assistantService;
    private final SupportTimelineService timelineService;

    public OpsTicketController(
            SupportTicketService ticketService,
            SupportTicketAttachmentService attachmentService,
            SupportEvidenceService evidenceService,
            SupportAssistantService assistantService,
            SupportTimelineService timelineService) {
        this.ticketService = ticketService;
        this.attachmentService = attachmentService;
        this.evidenceService = evidenceService;
        this.assistantService = assistantService;
        this.timelineService = timelineService;
    }

    @GetMapping("/{ticketNo}/timeline")
    @Operation(summary = "工单处理时间线（成功审计动作 + 读者补充 + 评价；含操作人显示名/邮箱）")
    public SupportTimelineService.TimelinePage timeline(
            @PathVariable String ticketNo,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return timelineService.forOps(ticketNo, cursor, limit);
    }

    @GetMapping
    @Operation(summary = "工单队列（可按状态过滤，keyset 分页；分诊字段与工作人员一并返回）")
    public SupportTicketService.TicketPage list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return ticketService.listForOps(status, beforeId, limit);
    }

    @GetMapping("/{ticketNo}")
    @Operation(summary = "工单详情（含读者邮箱、完整对话、证据附件与 SLA/分诊字段）")
    public SupportTicketService.TicketView detail(@PathVariable String ticketNo) {
        return ticketService.detailForOps(ticketNo);
    }

    @PostMapping("/{ticketNo}/claim")
    @Operation(summary = "认领工单（幂等；已被他人认领返回 409）")
    public SupportTicketService.TicketView claim(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.claim(principal.userId(), ticketNo);
    }

    @PostMapping("/{ticketNo}/assign")
    @Operation(summary = "派发给指定工作人员（校验值班/类别/容量；审计 TICKET_ASSIGNED）")
    public SupportTicketService.TicketView assign(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody AssignRequest request) {
        return ticketService.assign(principal.userId(), ticketNo, request.staffId());
    }

    @PostMapping("/{ticketNo}/auto-assign")
    @Operation(summary = "按值班/类别/负载自动派发给最合适的工作人员（无人可用 409）")
    public SupportTicketService.TicketView autoAssign(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.autoAssign(principal.userId(), ticketNo);
    }

    @PostMapping("/{ticketNo}/release")
    @Operation(summary = "退回待办池（仅处理中且已分派的工单；审计 TICKET_RELEASED）")
    public SupportTicketService.TicketView release(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable String ticketNo) {
        return ticketService.release(principal.userId(), ticketNo);
    }

    @PostMapping("/{ticketNo}/retriage")
    @Operation(summary = "运营改写分诊（类别/优先级/标签，priority_source 置 OPS；审计 TICKET_RETRIAGED）")
    public SupportTicketService.TicketView retriage(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @RequestBody RetriageRequest request) {
        return ticketService.retriage(
                principal.userId(), ticketNo, request.category(), request.priority(), request.tags());
    }

    @GetMapping("/{ticketNo}/evidence")
    @Operation(summary = "只读证据包：订单/退款/请求/订阅/钱包/对账差异/历史工单 + evidenceRefs")
    public SupportEvidenceService.EvidencePack evidence(@PathVariable String ticketNo) {
        return evidenceService.build(ticketService.requireTicket(ticketNo));
    }

    @PostMapping("/{ticketNo}/messages")
    @Operation(summary = "运营回复（未认领时自动认领；可带 assistantRunId 表示采用草稿；通知读者）")
    public SupportTicketService.TicketView reply(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody OpsReplyRequest request) {
        return ticketService.replyAsOps(principal.userId(), ticketNo, request.body(), request.assistantRunId());
    }

    @PostMapping("/{ticketNo}/resolve")
    @Operation(summary = "解决工单：结论 + 说明（REFUNDED 需已有真实退款单；通知读者）")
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

    @GetMapping("/{ticketNo}/attachments/{attachmentId}")
    @Operation(summary = "下载工单附件（运营；nosniff + attachment 处置）")
    public ResponseEntity<ByteArrayResource> downloadAttachment(
            @PathVariable String ticketNo, @PathVariable long attachmentId) {
        return AttachmentResponse.of(attachmentService.contentForOps(ticketNo, attachmentId));
    }

    @PostMapping(value = "/{ticketNo}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "运营上传证据附件（如账本导出；同样经过类型/大小/扫描校验）")
    public SupportTicketService.AttachmentMeta uploadAttachment(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @RequestPart("file") MultipartFile file)
            throws IOException {
        return attachmentService.addAsOps(
                principal.userId(), ticketNo, file.getOriginalFilename(), file.getContentType(), file.getBytes());
    }

    @PostMapping("/{ticketNo}/refund")
    @Operation(summary = "对工单关联订单发起全额退款（幂等键绑定工单号；写审计）")
    public SupportTicketService.TicketView refund(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody TicketRefundRequest request) {
        return ticketService.refundLinkedOrder(principal.userId(), ticketNo, request.reason());
    }

    @PostMapping("/{ticketNo}/assistant")
    @Operation(summary = "生成助手建议（SUMMARY/DRAFT/ACTIONS；只返回建议、不发送；每次生成留 assistant_runs）")
    public SupportAssistantService.AssistantResult assistant(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String ticketNo,
            @Valid @RequestBody AssistantRequest request) {
        return assistantService.generate(principal.userId(), ticketNo, request.kind());
    }

    @GetMapping("/{ticketNo}/assistant/runs")
    @Operation(summary = "助手生成历史（最近 N 条，含 provider/status/耗时/输出）")
    public List<SupportAssistantService.AssistantRunView> assistantRuns(
            @PathVariable String ticketNo, @RequestParam(required = false) Integer limit) {
        return assistantService.runs(ticketNo, limit);
    }

    public record TicketRefundRequest(
            @NotBlank @Size(max = 200) String reason) {}

    public record AssignRequest(Long staffId) {}

    public record RetriageRequest(String category, String priority, String tags) {}

    public record AssistantRequest(@NotBlank String kind) {}

    public record OpsReplyRequest(
            @NotBlank @Size(max = 2000) String body, Long assistantRunId) {}

    public record ResolveRequest(
            @NotBlank @Size(max = 16) String resolution,
            @NotBlank @Size(max = 500) String note) {}
}
