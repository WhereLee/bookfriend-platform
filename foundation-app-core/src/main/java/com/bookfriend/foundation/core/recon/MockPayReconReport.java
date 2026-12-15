package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;
import java.util.List;

public record MockPayReconReport(
        long id,
        LocalDateTime runAt,
        String scope,
        String status,
        int mismatchCount,
        List<MockPayReconCheck> checks,
        String diffJson) {
}
