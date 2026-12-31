package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.support.mapper.SupportTicketAttachmentMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketAttachmentRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Evidence attachments for support tickets. Readers may attach small files (PNG / JPEG / WebP /
 * PDF / plain text, bounded count and size); the declared type must match the magic bytes so a
 * renamed script cannot hide behind an image type. Content is served only to the ticket owner or
 * an ops operator, always with {@code X-Content-Type-Options: nosniff}.
 */
@Service
public class SupportTicketAttachmentService {

    private static final Logger log = LoggerFactory.getLogger(SupportTicketAttachmentService.class);
    private static final int MAX_FILE_NAME = 120;
    private static final Map<String, String> EXTENSIONS = Map.of(
            "image/png", "png",
            "image/jpeg", "jpg",
            "image/webp", "webp",
            "application/pdf", "pdf",
            "text/plain", "txt");

    private final SupportTicketMapper ticketMapper;
    private final SupportTicketAttachmentMapper attachmentMapper;
    private final SupportProperties supportProperties;
    private final Clock clock;

    public SupportTicketAttachmentService(
            SupportTicketMapper ticketMapper,
            SupportTicketAttachmentMapper attachmentMapper,
            SupportProperties supportProperties,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.attachmentMapper = attachmentMapper;
        this.supportProperties = supportProperties;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public SupportTicketService.AttachmentMeta addAsReader(
            long userId, String ticketNo, String rawFileName, String rawContentType, byte[] content) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (SupportTicketService.STATUS_CLOSED.equals(ticket.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "工单已结案，不能继续上传附件");
        }
        String contentType = normalizeContentType(rawContentType);
        if (!EXTENSIONS.containsKey(contentType)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "仅支持 PNG / JPEG / WebP / PDF / 纯文本附件");
        }
        if (content == null || content.length == 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "附件内容为空");
        }
        if (content.length > supportProperties.getMaxAttachmentBytes()) {
            throw new ApiException(
                    ErrorCode.INVALID_REQUEST,
                    "附件超过大小上限（" + (supportProperties.getMaxAttachmentBytes() / (1024 * 1024)) + " MB）");
        }
        if (!sniffMatches(contentType, content)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "附件内容与声明的文件类型不符");
        }
        int existing = attachmentMapper.countByTicket(ticket.getId());
        if (existing >= supportProperties.getMaxAttachmentsPerTicket()) {
            throw new ApiException(
                    ErrorCode.CONFLICT, "每个工单最多 " + supportProperties.getMaxAttachmentsPerTicket() + " 个附件");
        }
        Instant now = clock.instant();
        SupportTicketAttachmentRow row = new SupportTicketAttachmentRow();
        row.setTicketId(ticket.getId());
        row.setUploaderRole("READER");
        row.setUploaderId(userId);
        row.setFileName(sanitizeFileName(rawFileName, contentType));
        row.setContentType(contentType);
        row.setSizeBytes(content.length);
        row.setSha256(sha256Hex(content));
        row.setContent(content);
        row.setCreatedAt(now);
        attachmentMapper.insert(row);
        log.info(
                "support ticket attachment stored",
                StructuredArguments.kv("event", "support_ticket_attachment_stored"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("attachmentId", row.getId()),
                StructuredArguments.kv("contentType", contentType),
                StructuredArguments.kv("sizeBytes", content.length));
        return new SupportTicketService.AttachmentMeta(
                row.getId(), row.getFileName(), contentType, content.length, "READER", now);
    }

    public AttachmentContent contentForReader(long userId, String ticketNo, long attachmentId) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return load(ticket, attachmentId);
    }

    public AttachmentContent contentForOps(String ticketNo, long attachmentId) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return load(ticket, attachmentId);
    }

    private AttachmentContent load(SupportTicketRow ticket, long attachmentId) {
        SupportTicketAttachmentRow row = attachmentMapper.selectContent(ticket.getId(), attachmentId);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "附件不存在");
        }
        return new AttachmentContent(
                row.getId(), row.getFileName(), row.getContentType(), row.getSizeBytes(), row.getContent());
    }

    private static String normalizeContentType(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        int semicolon = value.indexOf(';');
        return semicolon >= 0 ? value.substring(0, semicolon).trim() : value;
    }

    private static boolean sniffMatches(String contentType, byte[] content) {
        return switch (contentType) {
            case "image/png" -> startsWith(content, new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
            case "image/jpeg" -> startsWith(content, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
            case "image/webp" ->
                content.length >= 12 && startsWith(content, ascii("RIFF")) && matchesAt(content, 8, ascii("WEBP"));
            case "application/pdf" -> startsWith(content, ascii("%PDF-"));
            case "text/plain" -> isPlainText(content);
            default -> false;
        };
    }

    private static boolean isPlainText(byte[] content) {
        for (byte b : content) {
            if (b == 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean startsWith(byte[] content, byte[] prefix) {
        return matchesAt(content, 0, prefix);
    }

    private static boolean matchesAt(byte[] content, int offset, byte[] expected) {
        if (content.length < offset + expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (content[offset + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private static String sanitizeFileName(String rawFileName, String contentType) {
        String name = rawFileName == null ? "" : rawFileName;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        StringBuilder cleaned = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '"' || c == '/' || c == '\\') {
                continue;
            }
            cleaned.append(c);
        }
        String result = cleaned.toString().trim();
        if (result.isEmpty()) {
            result = "attachment." + EXTENSIONS.get(contentType);
        }
        if (result.length() > MAX_FILE_NAME) {
            int dot = result.lastIndexOf('.');
            String ext = dot > 0 && result.length() - dot <= 8 ? result.substring(dot) : "";
            result = result.substring(0, MAX_FILE_NAME - ext.length()) + ext;
        }
        return result;
    }

    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Attachment metadata plus bytes, used only to build the download response. */
    public record AttachmentContent(long id, String fileName, String contentType, int sizeBytes, byte[] content) {}
}
