package com.bookfriend.foundation.core.ops;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DataRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(DataRetentionJob.class);

    private final ArchiveService archive;
    private final int outboxDays;
    private final int consumedDays;
    private final int auditDays;
    private final int reconDays;

    public DataRetentionJob(ArchiveService archive,
                            @Value("${bookfriend.retention.outbox-days:7}") int outboxDays,
                            @Value("${bookfriend.retention.consumed-days:14}") int consumedDays,
                            @Value("${bookfriend.retention.audit-days:90}") int auditDays,
                            @Value("${bookfriend.retention.recon-days:90}") int reconDays) {
        this.archive = archive;
        this.outboxDays = Math.max(1, outboxDays);
        this.consumedDays = Math.max(1, consumedDays);
        this.auditDays = Math.max(1, auditDays);
        this.reconDays = Math.max(1, reconDays);
    }

    @Scheduled(cron = "${bookfriend.retention.cron:0 30 3 * * *}")
    public void run() {
        try {
            int archived = runOnce();
            if (archived > 0) {
                log.info("data retention archived and removed {} rows", archived);
            }
        } catch (RuntimeException error) {
            log.warn("data retention job failed", error);
        }
    }

    public int runOnce() {
        return archive.archiveDue(outboxDays, consumedDays, auditDays, reconDays);
    }
}
