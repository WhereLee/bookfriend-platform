package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.notify.model.OutboundMessageRow;
import com.bookfriend.gateway.notify.service.OutboundMessageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Ops view of the mock outbound channel inbox (email / SMS sandbox). */
@RestController
@RequestMapping("/api/ops/outbound-messages")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Outbound", description = "查看 mock 外发通道（邮件/短信）最近记录，演示用")
public class OpsOutboundController {

    private final OutboundMessageService outboundMessageService;

    public OpsOutboundController(OutboundMessageService outboundMessageService) {
        this.outboundMessageService = outboundMessageService;
    }

    @GetMapping
    @Operation(summary = "最近的外发消息（mock 通道，含验证码仅供本地演示）")
    public OutboundPage recent(@RequestParam(required = false) Integer limit) {
        return new OutboundPage(outboundMessageService.recent(limit));
    }

    public record OutboundPage(List<OutboundMessageRow> items) {}
}
