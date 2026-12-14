package com.bookfriend.foundation.catalog.service;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class FileStorage {

    private static final long MAX_BYTES = 80L * 1024 * 1024;

    private final Path root;

    public FileStorage(@Value("${bookfriend.uploads.dir:/data/uploads}") String rootDir) {
        this.root = Path.of(rootDir).toAbsolutePath().normalize();
    }

    @PostConstruct
    void init() throws IOException {
        Files.createDirectories(root);
    }

    public Stored store(long userId, InputStream input) {
        Path temp = null;
        boolean moved = false;
        try {
            Path userDir = root.resolve(Long.toString(userId));
            Files.createDirectories(userDir);
            temp = Files.createTempFile(userDir, "upload-", ".tmp");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (InputStream in = input; OutputStream out = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    size += read;
                    if (size > MAX_BYTES) {
                        throw new CatalogExceptions.UploadTooLargeException();
                    }
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
            }
            if (size == 0) {
                throw new CatalogExceptions.InvalidUploadException("文件为空");
            }
            String storageKey = userId + "/" + UUID.randomUUID() + ".bin";
            Path target = resolve(storageKey);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            moved = true;
            return new Stored(storageKey, HexFormat.of().formatHex(digest.digest()), size);
        } catch (CatalogExceptions.UploadTooLargeException | CatalogExceptions.InvalidUploadException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("文件存储失败", error);
        } finally {
            if (!moved && temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {

                }
            }
        }
    }

    public void deleteQuietly(String storageKey) {
        try {
            Files.deleteIfExists(resolve(storageKey));
        } catch (Exception ignored) {

        }
    }

    public Path resolve(String storageKey) {
        Path path = root.resolve(storageKey).normalize();
        if (!path.startsWith(root)) {
            throw new CatalogExceptions.InvalidUploadException("非法存储路径");
        }
        return path;
    }

    public record Stored(String storageKey, String sha256, long size) {
    }
}
