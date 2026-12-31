package com.bookfriend.gateway.support.assistant;

import com.bookfriend.gateway.support.service.SupportEvidenceService;
import java.util.List;

/** Everything an assistant generator may see: ticket header, thread lines and the evidence pack. */
public record AssistantContext(
        String ticketNo,
        String category,
        String priority,
        String status,
        String subject,
        String requestId,
        String orderNo,
        String resolution,
        List<String> thread,
        SupportEvidenceService.EvidencePack evidence) {}
