package com.bookfriend.foundation.core.idempotency;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;

public final class LegacyBackfillBackupGate {

    private LegacyBackfillBackupGate() {
    }

    public static Path verify(String directory, int maxAgeMinutes) {
        if (directory == null || directory.isBlank()) {
            throw new IllegalArgumentException("--confirm-backup=<dir> is required for apply");
        }
        Path dir = Path.of(directory).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("backup directory not found: " + dir);
        }
        Path dump = dir.resolve("foundation.sql.gz");
        Path sums = dir.resolve("SHA256SUMS");
        Path metadata = dir.resolve("metadata.txt");
        if (!Files.isRegularFile(dump)) {
            throw new IllegalArgumentException("backup dump missing: " + dump);
        }
        if (!Files.isRegularFile(sums)) {
            throw new IllegalArgumentException("backup SHA256SUMS missing: " + sums);
        }
        if (!Files.isRegularFile(metadata)) {
            throw new IllegalArgumentException("backup metadata.txt missing: " + metadata);
        }
        verifyChecksum(dir, dump, sums);
        verifyAge(metadata, maxAgeMinutes);
        return dir;
    }

    private static void verifyChecksum(Path dir, Path dump, Path sums) {
        try {
            String expected = null;
            List<String> lines = Files.readAllLines(sums, StandardCharsets.UTF_8);
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 2);
                if (parts.length == 2 && parts[1].replaceFirst("^\\*", "").equals("foundation.sql.gz")) {
                    expected = parts[0].toLowerCase();
                    break;
                }
            }
            if (expected == null) {
                throw new IllegalArgumentException("foundation.sql.gz missing from SHA256SUMS");
            }
            String actual = sha256(dump);
            if (!expected.equals(actual)) {
                throw new IllegalArgumentException("foundation.sql.gz checksum mismatch");
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("cannot read backup checksums: " + error.getMessage(), error);
        }
    }

    private static void verifyAge(Path metadata, int maxAgeMinutes) {
        if (maxAgeMinutes <= 0) {
            return;
        }
        try {
            String created = null;
            for (String line : Files.readAllLines(metadata, StandardCharsets.UTF_8)) {
                if (line.startsWith("created_at=")) {
                    created = line.substring("created_at=".length()).trim();
                    break;
                }
            }
            if (created == null) {
                throw new IllegalArgumentException("backup metadata missing created_at");
            }
            Instant createdAt;
            try {
                createdAt = OffsetDateTime.parse(created).toInstant();
            } catch (DateTimeParseException error) {
                throw new IllegalArgumentException("backup metadata created_at is not ISO-8601");
            }
            Duration age = Duration.between(createdAt, Instant.now());
            if (age.toMinutes() > maxAgeMinutes) {
                throw new IllegalArgumentException("backup is older than " + maxAgeMinutes
                        + " minutes (created_at=" + created + ")");
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("cannot read backup metadata: " + error.getMessage(), error);
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
