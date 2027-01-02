package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.support.mapper.SupportTicketAttachmentMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketAttachmentRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
    private static final String STORAGE_DB = "DB";
    private static final String STORAGE_FILE = "FILE";
    private static final String EICAR_MARKER = "EICAR-STANDARD-ANTIVIRUS-TEST-FILE";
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

    @AuditLog(action = "TICKET_ATTACHMENT_ADDED", targetType = "TICKET", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public SupportTicketService.AttachmentMeta addAsReader(
            long userId, String ticketNo, String rawFileName, String rawContentType, byte[] content) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null || ticket.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return store(ticket, ticketNo, "READER", userId, rawFileName, rawContentType, content);
    }

    /** Ops may add evidence (e.g. ledger export) to a ticket that is not closed yet. */
    @Transactional(rollbackFor = Exception.class)
    public SupportTicketService.AttachmentMeta addAsOps(
            long operatorId, String ticketNo, String rawFileName, String rawContentType, byte[] content) {
        SupportTicketRow ticket = ticketMapper.selectByTicketNoForUpdate(ticketNo);
        if (ticket == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        if (ticket.getAssignedOpsId() != null && ticket.getAssignedOpsId().longValue() != operatorId) {
            throw new ApiException(ErrorCode.CONFLICT, "该工单已由其他工作人员受理，不能代为操作");
        }
        return store(ticket, ticketNo, "OPS", operatorId, rawFileName, rawContentType, content);
    }

    private SupportTicketService.AttachmentMeta store(
            SupportTicketRow ticket,
            String ticketNo,
            String uploaderRole,
            long uploaderId,
            String rawFileName,
            String rawContentType,
            byte[] content) {
        if (SupportTicketService.STATUS_CLOSED.equals(ticket.getStatus())
                || ("READER".equals(uploaderRole) && SupportTicketService.STATUS_RESOLVED.equals(ticket.getStatus()))) {
            throw new ApiException(
                    ErrorCode.CONFLICT, "READER".equals(uploaderRole) ? "工单已解决或已结案，不能继续上传附件" : "工单已结案，不能继续上传附件");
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
        if (containsEicar(content)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "附件未通过安全扫描（EICAR 测试特征）");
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
        // SUP-18: per-user rolling 24h upload quota (count + bytes), independent of ticket count.
        int dailyCountLimit = supportProperties.getAttachmentDailyCountLimit();
        long dailyBytesLimit = supportProperties.getAttachmentDailyBytesLimit();
        if (dailyCountLimit > 0 || dailyBytesLimit > 0) {
            Instant since = now.minus(24, java.time.temporal.ChronoUnit.HOURS);
            if (dailyCountLimit > 0 && attachmentMapper.countByUploaderSince(uploaderId, since) >= dailyCountLimit) {
                throw new ApiException(ErrorCode.RATE_LIMITED, "24 小时内上传附件次数已达上限").withRetryAfter(3600);
            }
            if (dailyBytesLimit > 0
                    && attachmentMapper.sumBytesByUploaderSince(uploaderId, since) + content.length > dailyBytesLimit) {
                throw new ApiException(ErrorCode.RATE_LIMITED, "24 小时内上传附件总大小已达上限").withRetryAfter(3600);
            }
        }
        String sha256 = sha256Hex(content);
        boolean fileStorage = "file".equalsIgnoreCase(supportProperties.getAttachmentStorage());
        SupportTicketAttachmentRow row = new SupportTicketAttachmentRow();
        row.setTicketId(ticket.getId());
        row.setUploaderRole(uploaderRole);
        row.setUploaderId(uploaderId);
        row.setFileName(sanitizeFileName(rawFileName, contentType));
        row.setContentType(contentType);
        row.setSizeBytes(content.length);
        row.setSha256(sha256);
        if (fileStorage) {
            row.setStorage(STORAGE_FILE);
            row.setStorageKey(sha256);
            writeFile(sha256, content);
        } else {
            row.setStorage(STORAGE_DB);
            row.setContent(content);
        }
        row.setCreatedAt(now);
        attachmentMapper.insert(row);
        log.info(
                "support ticket attachment stored",
                StructuredArguments.kv("event", "support_ticket_attachment_stored"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("ticketNo", ticketNo),
                StructuredArguments.kv("attachmentId", row.getId()),
                StructuredArguments.kv("uploaderRole", uploaderRole),
                StructuredArguments.kv("storage", row.getStorage()),
                StructuredArguments.kv("contentType", contentType),
                StructuredArguments.kv("sizeBytes", content.length));
        return new SupportTicketService.AttachmentMeta(
                row.getId(), row.getFileName(), contentType, content.length, uploaderRole, now);
    }

    /**
     * SUP-16: content-addressed files are written to a temp file first and only renamed into place
     * after the database transaction commits, so a rolled-back insert never leaves an orphan behind
     * and concurrent uploads of the same bytes never observe a half-written target.
     */
    private void writeFile(String key, byte[] content) {
        Path dir = Path.of(supportProperties.getAttachmentDir());
        Path target = dir.resolve(key);
        Path temp = null;
        try {
            Files.createDirectories(dir);
            if (Files.exists(target)) {
                return; // same sha256 content already stored
            }
            temp = dir.resolve(key + ".tmp-" + java.util.UUID.randomUUID());
            Files.write(temp, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            final Path staging = temp;
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                try {
                                    Files.move(
                                            staging,
                                            target,
                                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                                } catch (IOException e) {
                                    try {
                                        Files.move(staging, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                    } catch (IOException fallback) {
                                        log.error(
                                                "attachment file move failed",
                                                StructuredArguments.kv("event", "attachment_file_move_failed"),
                                                StructuredArguments.kv("outcome", "failed"),
                                                fallback);
                                    }
                                }
                            }

                            @Override
                            public void afterCompletion(int status) {
                                if (status
                                        != org.springframework.transaction.support.TransactionSynchronization
                                                .STATUS_COMMITTED) {
                                    try {
                                        Files.deleteIfExists(staging);
                                    } catch (IOException ignored) {
                                        // best effort: the orphan cleaner sweeps stale temp files
                                    }
                                }
                            }
                        });
            } else {
                Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            throw new IllegalStateException("failed to store attachment file", e);
        }
    }

    private byte[] readFile(String key) {
        if (key == null || !key.matches("^[a-f0-9]{64}$")) {
            throw new IllegalStateException("invalid attachment storage key");
        }
        try {
            return Files.readAllBytes(
                    Path.of(supportProperties.getAttachmentDir()).resolve(key));
        } catch (IOException e) {
            throw new IllegalStateException("attachment file is missing", e);
        }
    }

    private static boolean containsEicar(byte[] content) {
        String text = new String(content, StandardCharsets.ISO_8859_1);
        return text.contains(EICAR_MARKER);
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
        byte[] content = STORAGE_FILE.equals(row.getStorage()) ? readFile(row.getStorageKey()) : row.getContent();
        if (content == null) {
            throw new IllegalStateException("attachment content is missing");
        }
        return new AttachmentContent(row.getId(), row.getFileName(), row.getContentType(), row.getSizeBytes(), content);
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
            case "application/pdf" -> isSafePdf(content);
            case "text/plain" -> isPlainText(content);
            default -> false;
        };
    }

    /**
     * SUP-17: plain text must be valid UTF-8 (no NUL, no UTF-16/UTF-32 surrogate bytes), so a
     * binary payload cannot be smuggled in under text/plain.
     */
    private static boolean isPlainText(byte[] content) {
        for (byte b : content) {
            if (b == 0) {
                return false;
            }
        }
        try {
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(content));
            return true;
        } catch (java.nio.charset.CharacterCodingException e) {
            return false;
        }
    }

    /**
     * SUP-17: PDFs are opened inline by browsers, so require a well-formed header + trailer and
     * reject embedded JavaScript actions that the browser PDF viewer could execute.
     */
    private static boolean isSafePdf(byte[] content) {
        if (!startsWith(content, ascii("%PDF-"))) {
            return false;
        }
        int tailStart = Math.max(0, content.length - 1024);
        String tail = new String(content, tailStart, content.length - tailStart, StandardCharsets.ISO_8859_1);
        if (!tail.contains("%%EOF")) {
            return false;
        }
        String body = new String(content, StandardCharsets.ISO_8859_1);
        return !body.contains("/JavaScript") && !body.contains("/JS");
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
