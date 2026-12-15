package com.bookfriend.foundation.core.ops;

import java.time.LocalDateTime;

public record ArchiveManifest(long id, String archiveType, String filePath, long rowCount,
                              String sha256, long sizeBytes, LocalDateTime createdAt) {
}
