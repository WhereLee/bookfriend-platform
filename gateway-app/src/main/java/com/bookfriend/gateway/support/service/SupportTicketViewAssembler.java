package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.support.mapper.SupportTicketAttachmentMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketAttachmentRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Ticket response view assembly (extracted from {@link SupportTicketService}): loads message
 * threads and attachment metadata and maps rows into ops/reader views with the SUP-3 field split.
 */
@Component
public class SupportTicketViewAssembler {

    private final SupportTicketMapper ticketMapper;
    private final SupportTicketAttachmentMapper attachmentMapper;

    public SupportTicketViewAssembler(
            SupportTicketMapper ticketMapper, SupportTicketAttachmentMapper attachmentMapper) {
        this.ticketMapper = ticketMapper;
        this.attachmentMapper = attachmentMapper;
    }

    public SupportTicketService.TicketView toView(SupportTicketRow row, boolean opsView) {
        List<SupportTicketService.TicketMessageView> messages = ticketMapper.listMessages(row.getId()).stream()
                .map(message -> new SupportTicketService.TicketMessageView(
                        message.getId(),
                        message.getAuthorRole(),
                        message.getBody(),
                        message.getCreatedAt(),
                        message.getAssistantRunId()))
                .toList();
        List<SupportTicketService.AttachmentMeta> attachments = attachmentMapper.listByTicket(row.getId()).stream()
                .map(SupportTicketViewAssembler::toAttachmentMeta)
                .toList();
        Long assignedOpsId = row.getAssignedOpsId();
        String staffName = null;
        if (assignedOpsId != null) {
            staffName = row.getStaffName() == null ? "工作人员" : row.getStaffName();
            if (!opsView) {
                assignedOpsId = null;
            }
        }
        return new SupportTicketService.TicketView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getResolution(),
                row.getResolutionNote(),
                assignedOpsId,
                staffName,
                opsView ? row.getUserId() : null,
                opsView ? row.getUserEmail() : null,
                row.getPriority(),
                row.getPrioritySource(),
                SupportStaffService.splitCsv(row.getTags()),
                row.getTriageRule(),
                row.getPossibleDuplicateOf(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getClosedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstRespondedAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getRefundNo(),
                row.getEscalatedAt(),
                row.getAssignedAt(),
                row.getReopenCount(),
                row.getSatisfaction(),
                row.getSatisfactionNote(),
                row.getRatedAt(),
                messages,
                attachments);
    }

    /**
     * SUP-3: reader-facing ticket view. Only reader-visible fields are mapped; internal triage and
     * dispatch data (priority/prioritySource/tags/triageRule/possibleDuplicateOf/escalatedAt/
     * reopenCount/refundNo/userId/userEmail/assignedOpsId) never leave the server for a reader.
     */
    public SupportTicketService.ReaderTicketView toReaderView(SupportTicketRow row) {
        List<SupportTicketService.TicketMessageView> messages = ticketMapper.listMessages(row.getId()).stream()
                .map(message -> new SupportTicketService.TicketMessageView(
                        message.getId(),
                        message.getAuthorRole(),
                        message.getBody(),
                        message.getCreatedAt(),
                        message.getAssistantRunId()))
                .toList();
        List<SupportTicketService.AttachmentMeta> attachments = attachmentMapper.listByTicket(row.getId()).stream()
                .map(SupportTicketViewAssembler::toAttachmentMeta)
                .toList();
        String staffName =
                row.getAssignedOpsId() == null ? null : (row.getStaffName() == null ? "工作人员" : row.getStaffName());
        return new SupportTicketService.ReaderTicketView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                row.getResolution(),
                row.getResolutionNote(),
                staffName,
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getClosedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstRespondedAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getAssignedAt(),
                row.getSatisfaction(),
                row.getSatisfactionNote(),
                row.getRatedAt(),
                messages,
                attachments);
    }

    public SupportTicketService.ReaderSummaryView toReaderSummary(SupportTicketRow row) {
        String staffName =
                row.getAssignedOpsId() == null ? null : (row.getStaffName() == null ? "工作人员" : row.getStaffName());
        return new SupportTicketService.ReaderSummaryView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                staffName,
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getClosedAt());
    }

    private static SupportTicketService.AttachmentMeta toAttachmentMeta(SupportTicketAttachmentRow row) {
        return new SupportTicketService.AttachmentMeta(
                row.getId(),
                row.getFileName(),
                row.getContentType(),
                row.getSizeBytes(),
                row.getUploaderRole(),
                row.getCreatedAt());
    }

    public SupportTicketService.TicketSummaryView toSummary(SupportTicketRow row, boolean opsView) {
        Long assignedOpsId = row.getAssignedOpsId();
        String staffName = null;
        if (assignedOpsId != null) {
            staffName = row.getStaffName() == null ? "工作人员" : row.getStaffName();
            if (!opsView) {
                assignedOpsId = null;
            }
        }
        return new SupportTicketService.TicketSummaryView(
                row.getTicketNo(),
                row.getCategory(),
                row.getSubject(),
                row.getStatus(),
                row.getRequestId(),
                row.getOrderNo(),
                assignedOpsId,
                staffName,
                opsView ? row.getUserId() : null,
                opsView ? row.getUserEmail() : null,
                row.getPriority(),
                SupportStaffService.splitCsv(row.getTags()),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getResolvedAt(),
                row.getFirstResponseDueAt(),
                row.getResolveDueAt(),
                row.getFirstResponseBreachedAt(),
                row.getResolveBreachedAt(),
                row.getRefundNo(),
                row.getEscalatedAt(),
                row.getAssignedAt(),
                row.getReopenCount());
    }
}
