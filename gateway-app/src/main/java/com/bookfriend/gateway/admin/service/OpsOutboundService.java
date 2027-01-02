package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.common.log.LogMasking;
import com.bookfriend.gateway.notify.model.OutboundMessageRow;
import com.bookfriend.gateway.notify.service.OutboundMessageService;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * OPS-3 / OPS-NEW-3: admin-owned read model for the mock outbound inbox. Recipients and any
 * 6-digit verification code are masked here so the web layer never touches notify rows.
 */
@Service
public class OpsOutboundService {

    private static final Pattern CODE_PATTERN = Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");
    private static final Pattern PHONE_PATTERN = Pattern.compile("^(\\+?\\d{2,3})\\d+(\\d{4})$");

    private final OutboundMessageService outboundMessageService;

    public OpsOutboundService(OutboundMessageService outboundMessageService) {
        this.outboundMessageService = outboundMessageService;
    }

    public OutboundPage recent(Integer limit) {
        return new OutboundPage(outboundMessageService.recent(limit).stream()
                .map(OpsOutboundService::masked)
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
