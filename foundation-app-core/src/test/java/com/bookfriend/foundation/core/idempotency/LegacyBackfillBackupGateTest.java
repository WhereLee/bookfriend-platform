package com.bookfriend.foundation.core.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LegacyBackfillBackupGateTest {

    @TempDir
    Path tempDir;

    @Test
    void acceptsFreshBackupWithValidChecksum() throws Exception {
        Path dir = backup("dump-bytes", OffsetDateTime.now().toString());
        assertEquals(dir.toAbsolutePath().normalize(),
                LegacyBackfillBackupGate.verify(dir.toString(), 60));
    }

    @Test
    void rejectsTamperedDump() throws Exception {
        Path dir = backup("dump-bytes", OffsetDateTime.now().toString());
        Files.writeString(dir.resolve("foundation.sql.gz"), "tampered", StandardCharsets.UTF_8);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> LegacyBackfillBackupGate.verify(dir.toString(), 60));
        assertTrue(error.getMessage().contains("checksum"), error.getMessage());
    }

    @Test
    void rejectsStaleBackup() throws Exception {
        Path dir = backup("dump-bytes", OffsetDateTime.now().minusHours(25).toString());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> LegacyBackfillBackupGate.verify(dir.toString(), 60));
        assertTrue(error.getMessage().contains("older than"), error.getMessage());
    }

    @Test
    void rejectsMissingBackupDirectory() {
        assertThrows(IllegalArgumentException.class,
                () -> LegacyBackfillBackupGate.verify(tempDir.resolve("missing").toString(), 60));
        assertThrows(IllegalArgumentException.class,
                () -> LegacyBackfillBackupGate.verify("", 60));
    }

    private Path backup(String content, String createdAt) throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("backup-" + System.nanoTime()));
        Path dump = dir.resolve("foundation.sql.gz");
        Files.writeString(dump, content, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("metadata.txt"),
                "created_at=" + createdAt + "\ngit_revision=test\n", StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(dump)));
        Files.writeString(dir.resolve("SHA256SUMS"), sha + "  foundation.sql.gz\n",
                StandardCharsets.UTF_8);
        return dir;
    }
}
