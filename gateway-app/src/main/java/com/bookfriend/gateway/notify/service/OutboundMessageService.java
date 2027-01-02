package com.bookfriend.gateway.notify.service;

import com.bookfriend.gateway.notify.mapper.OutboundMessageMapper;
import com.bookfriend.gateway.notify.model.OutboundMessageRow;
import java.time.Clock;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Mock outbound channel (email / SMS sandbox): nothing leaves the process. Messages are stored in
 * {@code outbound_messages} so tests and the ops console can read the code that "would" have been
 * delivered; real SMTP / SMS gateways are out of scope for this local project.
 */
@Service
public class OutboundMessageService {

    private static final Logger log = LoggerFactory.getLogger(OutboundMessageService.class);
    public static final String CHANNEL_EMAIL = "EMAIL";
    public static final String CHANNEL_SMS = "SMS";
    private static final int MAX_LIMIT = 100;
    private static final int DEFAULT_LIMIT = 20;

    private final OutboundMessageMapper outboundMessageMapper;
    private final Clock clock;

    public OutboundMessageService(OutboundMessageMapper outboundMessageMapper, Clock clock) {
        this.outboundMessageMapper = outboundMessageMapper;
        this.clock = clock;
    }

    /** Mock email: records the message (including the verification code for sandbox demos). */
    public long sendEmail(String recipient, String template, String subject, String body, String code) {
        return send(CHANNEL_EMAIL, recipient, template, subject, body, code);
    }

    /** Mock SMS: records the message; same sandbox semantics as email. */
    public long sendSms(String recipient, String template, String body, String code) {
        return send(CHANNEL_SMS, recipient, template, null, body, code);
    }

    /** OPS-15: out-of-range limits are rejected (400) instead of being silently clamped. */
    public List<OutboundMessageRow> recent(Integer limit) {
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) {
            throw new com.bookfriend.gateway.common.api.ApiException(
                    com.bookfriend.gateway.common.api.ErrorCode.INVALID_REQUEST, "limit 必须在 1 到 " + MAX_LIMIT + " 之间");
        }
        return outboundMessageMapper.selectRecent(size);
    }

    private long send(String channel, String recipient, String template, String subject, String body, String code) {
        OutboundMessageRow row = new OutboundMessageRow();
        row.setChannel(channel);
        row.setRecipient(recipient);
        row.setTemplate(template);
        row.setSubject(subject);
        row.setBody(body);
        row.setCode(code);
        row.setCreatedAt(clock.instant());
        outboundMessageMapper.insert(row);
        log.info(
                "mock outbound message recorded",
                StructuredArguments.kv("event", "outbound_message_mocked"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("channel", channel),
                StructuredArguments.kv("template", template),
                StructuredArguments.kv("recipient", mask(recipient)),
                StructuredArguments.kv("messageId", row.getId()));
        return row.getId() == null ? 0L : row.getId();
    }

    private static String mask(String recipient) {
        if (recipient == null || recipient.isEmpty()) {
            return "-";
        }
        int at = recipient.indexOf('@');
        if (at > 0) {
            return recipient.charAt(0) + "***" + recipient.substring(at);
        }
        return recipient.length() <= 4
                ? "***"
                : recipient.substring(0, 3) + "****" + recipient.substring(recipient.length() - 2);
    }
}
