package com.bookfriend.foundation.core.ops;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/ops")
public class AdminOpsController {

    private final OpsSummaryMapper summary;

    public AdminOpsController(OpsSummaryMapper summary) {
        this.summary = summary;
    }

    @GetMapping("/summary")
    public OpsSummaryView summary() {
        return new OpsSummaryView(summary.pendingOutbox(), summary.deadOutbox(),
                summary.consumedEvents(), summary.latestReconStatus());
    }

    public record OpsSummaryView(long outboxNew, long outboxDead, long consumedEvents,
                                 String latestReconStatus) {
    }
}
