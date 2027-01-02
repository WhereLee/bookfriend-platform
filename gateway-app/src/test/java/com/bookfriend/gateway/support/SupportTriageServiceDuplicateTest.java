package com.bookfriend.gateway.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.support.model.SupportTicketRow;
import com.bookfriend.gateway.support.service.SupportTriageService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SUP-23: duplicate hint uses the 24h candidate window and title + description similarity. */
class SupportTriageServiceDuplicateTest {

    private final SupportTriageService triage = new SupportTriageService();

    @Test
    void rewordedTitleWithSameDescriptionIsFlagged() {
        Instant now = Instant.parse("2027-01-02T10:00:00Z");
        SupportTicketRow candidate = ticket("btk_old", "本月被扣了两次费用", "本月被扣了两次费用，请核对", now.minusSeconds(3600));
        SupportTriageService.TriageResult result =
                triage.triage("BILLING", "费用重复扣除了两次", "本月被扣了两次费用，请核对", null, null, List.of(candidate), now);
        assertThat(result.possibleDuplicateOf()).isEqualTo("btk_old");
    }

    @Test
    void candidatesOlderThanTheWindowAreIgnored() {
        Instant now = Instant.parse("2027-01-02T10:00:00Z");
        SupportTicketRow stale = ticket("btk_stale", "费用重复扣费", "费用重复扣费", now.minusSeconds(25 * 3600L));
        SupportTriageService.TriageResult result =
                triage.triage("BILLING", "费用重复扣费", "费用重复扣费", null, null, List.of(stale), now);
        assertThat(result.possibleDuplicateOf()).isNull();
    }

    private static SupportTicketRow ticket(String ticketNo, String subject, String description, Instant createdAt) {
        SupportTicketRow row = new SupportTicketRow();
        row.setTicketNo(ticketNo);
        row.setCategory("BILLING");
        row.setSubject(subject);
        row.setDescription(description);
        row.setCreatedAt(createdAt);
        return row;
    }
}
