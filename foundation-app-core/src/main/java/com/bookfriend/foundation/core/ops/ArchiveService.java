package com.bookfriend.foundation.core.ops;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ArchiveService {

    private static final Logger log = LoggerFactory.getLogger(ArchiveService.class);
    private static final DateTimeFormatter DATE_DIR = DateTimeFormatter.ofPattern("yyyy/MM");
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final JdbcTemplate jdbc;
    private final ArchiveManifestMapper manifests;
    private final JsonMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final Path archiveDir;
    private final int batchSize;
    private final int maxBatches;

    public ArchiveService(JdbcTemplate jdbc, ArchiveManifestMapper manifests, JsonMapper json,
                          MeterRegistry metrics, Clock clock,
                          @Value("${bookfriend.archive.dir:/data/archive}") String archiveDir,
                          @Value("${bookfriend.retention.batch-size:500}") int batchSize,
                          @Value("${bookfriend.retention.max-batches:100}") int maxBatches) {
        this.jdbc = jdbc;
        this.manifests = manifests;
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
        this.archiveDir = Path.of(archiveDir).toAbsolutePath().normalize();
        this.batchSize = Math.max(1, batchSize);
        this.maxBatches = Math.max(1, maxBatches);
    }

    @Transactional
    public int archiveDue(int outboxDays, int consumedDays, int auditDays, int reconDays) {
        LocalDateTime now = LocalDateTime.now(clock);
        int total = 0;
        total += archiveTable("outbox",
                "SELECT * FROM common_outbox WHERE status = 'PUBLISHED' AND published_at IS NOT NULL AND published_at < ? ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                "common_outbox", now.minusDays(outboxDays));
        total += archiveTable("consumed_events",
                "SELECT * FROM common_consumed_events WHERE consumed_at < ? ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                "common_consumed_events", now.minusDays(consumedDays));
        total += archiveTable("audit",
                "SELECT * FROM common_audit WHERE created_at < ? ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                "common_audit", now.minusDays(auditDays));
        total += archiveTable("recon",
                "SELECT * FROM recon_reports WHERE created_at < ? ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                "recon_reports", now.minusDays(reconDays));
        return total;
    }

    @Transactional
    public ExportResult exportBusinessOrders(int beforeDays, int limit) {
        if (beforeDays < 1) {
            throw new IllegalArgumentException("beforeDays 必须 >= 1");
        }
        int safeLimit = Math.min(5000, Math.max(1, limit));
        LocalDateTime cutoff = LocalDateTime.now(clock).minusDays(beforeDays);
        List<Long> orderIds = jdbc.queryForList("""
                SELECT id FROM ord_orders
                WHERE status IN ('FULFILLED','REFUNDED','CLOSED') AND created_at < ?
                ORDER BY id LIMIT ?
                """, Long.class, cutoff, safeLimit);
        if (orderIds.isEmpty()) {
            return new ExportResult(false, null);
        }
        List<Map<String, Object>> records = new ArrayList<>();
        for (Long orderId : orderIds) {
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("order", jdbc.queryForMap("SELECT * FROM ord_orders WHERE id = ?", orderId));
            record.put("items", jdbc.queryForList(
                    "SELECT * FROM ord_order_items WHERE order_id = ?", orderId));
            record.put("payments", jdbc.queryForList(
                    "SELECT * FROM pay_payments WHERE order_id = ?", orderId));
            record.put("refunds", jdbc.queryForList(
                    "SELECT * FROM pay_refunds WHERE order_id = ?", orderId));
            record.put("creditLots", jdbc.queryForList(
                    "SELECT * FROM wlt_credit_lots WHERE source_order_id = ?", orderId));
            record.put("payTxns", jdbc.queryForList("""
                    SELECT t.*, e.account_code, e.direction, e.amount_cents
                    FROM wlt_pay_txns t LEFT JOIN wlt_pay_entries e ON e.txn_id = t.id
                    WHERE t.ref_type = 'order' AND t.ref_id = ? ORDER BY t.id, e.id
                    """, orderId));
            record.put("tokenTxns", jdbc.queryForList("""
                    SELECT t.*, e.account_code, e.direction, e.amount_credits
                    FROM wlt_token_txns t LEFT JOIN wlt_token_entries e ON e.txn_id = t.id
                    WHERE t.ref_type = 'order' AND t.ref_id = ? ORDER BY t.id, e.id
                    """, orderId));
            records.add(record);
        }
        ArchiveManifest manifest = writeArchive("business_orders", records);
        return new ExportResult(true, manifest);
    }

    public List<ArchiveManifest> listManifests(String type, int limit) {
        int safeLimit = Math.min(200, Math.max(1, limit));
        String normalized = type == null || type.isBlank() ? null : type.trim();
        return manifests.list(normalized, safeLimit);
    }

    private int archiveTable(String type, String selectSql, String table, LocalDateTime cutoff) {
        int total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            List<Map<String, Object>> rows = jdbc.queryForList(selectSql, cutoff, batchSize);
            if (rows.isEmpty()) {
                break;
            }
            ArchiveManifest manifest = writeArchive(type, rows);
            if (manifest == null) {
                throw new IllegalStateException("归档 manifest 写入失败: " + type);
            }
            List<Long> ids = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                Object id = row.get("id");
                if (id instanceof Number number) {
                    ids.add(number.longValue());
                }
            }
            if (ids.size() != rows.size()) {
                throw new IllegalStateException("归档行缺少 id 字段: " + type);
            }
            try {
                deleteByIds(table, ids);
            } catch (RuntimeException error) {
                try {
                    Files.deleteIfExists(archiveDir.resolve(manifest.filePath()));
                } catch (IOException ignored) {
                }
                throw error;
            }
            total += rows.size();
            metrics.counter("archive_rows_total", "table", type).increment(rows.size());
            log.info("archived {} rows type={} file={} rows={}", rows.size(), type,
                    manifest.filePath(), manifest.rowCount());
            if (rows.size() < batchSize) {
                break;
            }
        }
        return total;
    }

    private void deleteByIds(String table, List<Long> ids) {
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        jdbc.update("DELETE FROM " + table + " WHERE id IN (" + placeholders + ")",
                ids.toArray());
    }

    private ArchiveManifest writeArchive(String type, List<Map<String, Object>> rows) {
        LocalDateTime now = LocalDateTime.now(clock);
        String relative = type + "/" + DATE_DIR.format(now) + "/" + FILE_TIME.format(now)
                + "-" + rows.size() + "-" + UUID.randomUUID().toString().substring(0, 8)
                + ".jsonl.gz";
        Path target = archiveDir.resolve(relative);
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long[] written = {0L};
            try (OutputStream fileOut = Files.newOutputStream(temp);
                 DigestOutputStream digestOut = new DigestOutputStream(fileOut, digest);
                 GZIPOutputStream gzip = new GZIPOutputStream(digestOut)) {
                for (Map<String, Object> row : rows) {
                    byte[] line = (json.writeValueAsString(row) + "\n")
                            .getBytes(StandardCharsets.UTF_8);
                    gzip.write(line);
                    written[0] += line.length;
                }
            }
            long size = Files.size(temp);
            if (size <= 0) {
                throw new IllegalStateException("归档文件为空: " + type);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            String sha = HexFormat.of().formatHex(digest.digest());
            manifests.insert(type, relative, rows.size(), sha, size, now);
            return manifests.findById(manifests.lastInsertId());
        } catch (IOException error) {
            throw new IllegalStateException("归档写入失败: " + type, error);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    public record ExportResult(boolean exported, ArchiveManifest manifest) {
    }
}
