package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.common.log.LogMasking;
import com.bookfriend.gateway.notify.model.OutboundMessageRow;
import com.bookfriend.gateway.notify.service.OutboundMessageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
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

    private static final Pattern CODE_PATTERN = Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");
    private static final Pattern PHONE_PATTERN = Pattern.compile("^(\\+?\\d{2,3})\\d+(\\d{4})$");

    private final OutboundMessageService outboundMessageService;

    public OpsOutboundController(OutboundMessageService outboundMessageService) {
        this.outboundMessageService = outboundMessageService;
    }

    @GetMapping
    @Operation(summary = "最近的外发消息（mock 通道；收件人与验证码已脱敏，不返回 code 字段）")
    public OutboundPage recent(@RequestParam(required = false) Integer limit) {
        return new OutboundPage(outboundMessageService.recent(limit).stream()
                .map(OpsOutboundController::masked)
                .toList());
    }

    private static OutboundMessageView masked(OutboundMessageRow row) {
        return new OutboundMessageView(
                row.getId(),
                row.getChannel(),
                maskRecipient(row.getRecipient()),
                row.getTemplate(),
                row.getSubject(),
                maskBody(row.getBody()),
                row.getCreatedAt());
    }

    private static String maskRecipient(String recipient) {
        if (recipient == null || recipient.isBlank()) {
            return recipient;
        }
        if (recipient.contains("@")) {
            return LogMasking.maskEmail(recipient);
        }
        var matcher = PHONE_PATTERN.matcher(recipient);
        if (matcher.matches()) {
            return matcher.group(1) + "****" + matcher.group(2);
        }
        return recipient.length() <= 4
                ? "****"
                : recipient.substring(0, 2) + "****" + recipient.substring(recipient.length() - 2);
    }

    private static String maskBody(String body) {
        return body == null ? null : CODE_PATTERN.matcher(body).replaceAll("******");
    }

    public record OutboundPage(List<OutboundMessageView> items) {}

    public record OutboundMessageView(
            Long id,
            String channel,
            String recipient,
            String template,
            String subject,
            String body,
            Instant createdAt) {}
}
