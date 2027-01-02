package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.support.mapper.SupportTicketAttachmentMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * SUP-16: garbage-collects orphaned attachment files on the filesystem backend — files whose
 * storage key is no longer referenced by any attachment row (e.g. left by a crashed instance) and
 * stale {@code *.tmp-*} staging files (e.g. left by a rollback). Only files older than a grace
 * period are removed so in-flight uploads are never touched.
 */
@Service
public class SupportAttachmentCleanupService {

    private static final long GRACE_SECONDS = 3600L;

    private final SupportTicketAttachmentMapper attachmentMapper;
    private final SupportProperties supportProperties;
    private final Clock clock;

    public SupportAttachmentCleanupService(
            SupportTicketAttachmentMapper attachmentMapper, SupportProperties supportProperties, Clock clock) {
        this.attachmentMapper = attachmentMapper;
        this.supportProperties = supportProperties;
        this.clock = clock;
    }

    public int cleanupOrphans() {
        if (!"file".equalsIgnoreCase(supportProperties.getAttachmentStorage())) {
            return 0;
        }
        Path dir = Path.of(supportProperties.getAttachmentDir());
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        Set<String> referenced = new HashSet<>(attachmentMapper.listStorageKeys());
        Instant cutoff = clock.instant().minusSeconds(GRACE_SECONDS);
        int removed = 0;
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> candidates = files.toList();
            for (Path path : candidates) {
                String name = path.getFileName().toString();
                boolean temp = name.contains(".tmp-");
                boolean contentFile = name.matches("^[a-f0-9]{64}$");
                if (!temp && !contentFile) {
                    continue;
                }
                if (!temp && referenced.contains(name)) {
                    continue;
                }
                Instant modified = Files.getLastModifiedTime(path).toInstant();
                if (modified.isAfter(cutoff)) {
                    continue;
                }
                if (Files.deleteIfExists(path)) {
                    removed++;
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("attachment orphan cleanup failed", e);
        }
        return removed;
    }
}
