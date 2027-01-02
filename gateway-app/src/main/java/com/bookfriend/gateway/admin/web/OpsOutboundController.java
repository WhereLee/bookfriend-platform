package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.admin.service.OpsOutboundService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ops view of the mock outbound channel inbox (email / SMS sandbox).
 *
 * <p>Verification codes stay sandbox-only: the API returns a masked recipient and body with any
 * 6-digit code redacted, and never returns the {@code code} column, so an ops account cannot take
 * over a reader account by reading password-reset codes from this endpoint.
 */
@RestController
@RequestMapping("/api/ops/outbound-messages")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Outbound", description = "查看 mock 外发通道（邮件/短信）最近记录（验证码已脱敏）")
public class OpsOutboundController {

    private final OpsOutboundService outboundService;

    public OpsOutboundController(OpsOutboundService outboundService) {
        this.outboundService = outboundService;
    }

    @GetMapping
    @Operation(summary = "最近的外发消息（mock 通道；收件人与验证码已脱敏，不返回 code 字段）")
    public OpsOutboundService.OutboundPage recent(@RequestParam(required = false) Integer limit) {
        return outboundService.recent(limit);
    }
}
