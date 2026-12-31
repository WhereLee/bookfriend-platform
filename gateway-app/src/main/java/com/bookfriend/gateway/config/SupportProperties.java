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

    /** Mailbox that receives mock SLA breach alerts (recorded in {@code outbound_messages}). */
    @NotBlank
    private String opsAlertEmail = "ops@bookfriend.local";

    /** Upper bound for one attachment (bytes); the multipart container limit sits slightly above. */
    @Min(1024)
    private long maxAttachmentBytes = 2_097_152L;

    /** Maximum number of attachments kept per ticket. */
    @Min(1)
    private int maxAttachmentsPerTicket = 5;

    public long getFirstResponseMinutes() {
        return firstResponseMinutes;
    }

    public void setFirstResponseMinutes(long firstResponseMinutes) {
        this.firstResponseMinutes = firstResponseMinutes;
    }

    public long getResolveMinutes() {
        return resolveMinutes;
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

    public int getMaxAttachmentsPerTicket() {
        return maxAttachmentsPerTicket;
    }

    public void setMaxAttachmentsPerTicket(int maxAttachmentsPerTicket) {
        this.maxAttachmentsPerTicket = maxAttachmentsPerTicket;
    }
}
