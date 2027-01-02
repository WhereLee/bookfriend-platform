package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Support ticket settings ({@code bf.gateway.support.*}): SLA clocks, alerts and attachment limits. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.support")
public class SupportProperties {

    /** First-response SLA: minutes from ticket creation to the first ops reply. */
    @Min(1)
    private long firstResponseMinutes = 240;

    /** Resolution SLA: minutes from ticket creation to the RESOLVED transition. */
    @Min(1)
    private long resolveMinutes = 1440;

    /**
     * SUP-24: optional per-priority override of the resolution SLA in minutes (keys P1/P2/P3).
     * Empty keeps the single {@code resolve-minutes} value for every priority.
     */
    private java.util.Map<String, Long> resolveMinutesByPriority = new java.util.LinkedHashMap<>();

    /** Mailbox that receives mock SLA breach alerts (recorded in {@code outbound_messages}). */
    @NotBlank
    private String opsAlertEmail = "ops@bookfriend.local";

    /** Upper bound for one attachment (bytes); the multipart container limit sits slightly above. */
    @Min(1024)
    private long maxAttachmentBytes = 2_097_152L;

    /** Maximum number of attachments kept per ticket. */
    @Min(1)
    private int maxAttachmentsPerTicket = 5;

    /** SUP-18: rolling 24h upload count per user (0 disables the quota). */
    @Min(0)
    private int attachmentDailyCountLimit = 50;

    /** SUP-18: rolling 24h upload bytes per user (0 disables the quota). */
    @Min(0)
    private long attachmentDailyBytesLimit = 20L * 1024 * 1024;

    /** Attachment storage backend: {@code db} (MEDIUMBLOB in-row, default) or {@code file}. */
    private String attachmentStorage = "db";

    /** Directory used when {@code attachmentStorage=file} (relative paths resolve from the work dir). */
    private String attachmentDir = "data/support-attachments";

    /** RESOLVED tickets older than this many days are closed by the SLA job. */
    @Min(1)
    private int autoCloseDays = 7;

    /**
     * A "helpful" KB vote with no new ticket from the same reader within this many minutes counts
     * as a deflected ticket (self-service solved it). Used only by the metrics query.
     */
    @Min(1)
    private int kbDeflectionWindowMinutes = 1440;

    /** SUP-22: lookback window (days) for KB metrics; 0 counts all time. */
    @Min(0)
    private int kbMetricsWindowDays = 30;

    public long getFirstResponseMinutes() {
        return firstResponseMinutes;
    }

    public void setFirstResponseMinutes(long firstResponseMinutes) {
        this.firstResponseMinutes = firstResponseMinutes;
    }

    public long getResolveMinutes() {
        return resolveMinutes;
    }

    /** Resolution SLA minutes for a priority, falling back to {@code resolveMinutes}. */
    public long resolveMinutesFor(String priority) {
        Long override = priority == null ? null : resolveMinutesByPriority.get(priority);
        return override != null && override > 0 ? override : resolveMinutes;
    }

    public java.util.Map<String, Long> getResolveMinutesByPriority() {
        return resolveMinutesByPriority;
    }

    public void setResolveMinutesByPriority(java.util.Map<String, Long> resolveMinutesByPriority) {
        this.resolveMinutesByPriority = resolveMinutesByPriority;
    }

    public void setResolveMinutes(long resolveMinutes) {
        this.resolveMinutes = resolveMinutes;
    }

    public String getOpsAlertEmail() {
        return opsAlertEmail;
    }

    public void setOpsAlertEmail(String opsAlertEmail) {
        this.opsAlertEmail = opsAlertEmail;
    }

    public long getMaxAttachmentBytes() {
        return maxAttachmentBytes;
    }

    public void setMaxAttachmentBytes(long maxAttachmentBytes) {
        this.maxAttachmentBytes = maxAttachmentBytes;
    }

    public int getAttachmentDailyCountLimit() {
        return attachmentDailyCountLimit;
    }

    public void setAttachmentDailyCountLimit(int attachmentDailyCountLimit) {
        this.attachmentDailyCountLimit = attachmentDailyCountLimit;
    }

    public long getAttachmentDailyBytesLimit() {
        return attachmentDailyBytesLimit;
    }

    public void setAttachmentDailyBytesLimit(long attachmentDailyBytesLimit) {
        this.attachmentDailyBytesLimit = attachmentDailyBytesLimit;
    }

    public int getMaxAttachmentsPerTicket() {
        return maxAttachmentsPerTicket;
    }

    public void setMaxAttachmentsPerTicket(int maxAttachmentsPerTicket) {
        this.maxAttachmentsPerTicket = maxAttachmentsPerTicket;
    }

    public String getAttachmentStorage() {
        return attachmentStorage;
    }

    public void setAttachmentStorage(String attachmentStorage) {
        this.attachmentStorage = attachmentStorage;
    }

    public String getAttachmentDir() {
        return attachmentDir;
    }

    public void setAttachmentDir(String attachmentDir) {
        this.attachmentDir = attachmentDir;
    }

    public int getAutoCloseDays() {
        return autoCloseDays;
    }

    public void setAutoCloseDays(int autoCloseDays) {
        this.autoCloseDays = autoCloseDays;
    }

    public int getKbMetricsWindowDays() {
        return kbMetricsWindowDays;
    }

    public void setKbMetricsWindowDays(int kbMetricsWindowDays) {
        this.kbMetricsWindowDays = kbMetricsWindowDays;
    }

    public int getKbDeflectionWindowMinutes() {
        return kbDeflectionWindowMinutes;
    }

    public void setKbDeflectionWindowMinutes(int kbDeflectionWindowMinutes) {
        this.kbDeflectionWindowMinutes = kbDeflectionWindowMinutes;
    }
}
