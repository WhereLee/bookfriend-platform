package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.admin.service.OpsOutboxService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.port.OutboxOpsPort;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** PAY-NEW-3: outbox dead-letter inspection and manual replay. */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Outbox", description = "本地消息表 FAILED 事件查询与重放")
public class OpsOutboxController {

    private final OpsOutboxService outboxService;

    public OpsOutboxController(OpsOutboxService outboxService) {
        this.outboxService = outboxService;
    }

    @GetMapping("/outbox")
    @Operation(summary = "查询 outbox 事件（可按状态过滤，keyset 分页）")
    public OutboxOpsPort.Page outbox(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return outboxService.list(status, beforeId, limit);
    }

    @PostMapping("/outbox/{eventId}/replay")
    @Operation(summary = "重放 FAILED 的 outbox 事件（重置为 PENDING、清零重试次数并写审计）")
    public OutboxOpsPort.OutboxEventView replay(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable long eventId) {
        return outboxService.replay(principal.userId(), eventId);
    }
}
