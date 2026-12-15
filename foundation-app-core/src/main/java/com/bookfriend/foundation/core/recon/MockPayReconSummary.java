package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;
import java.util.List;

public record MockPayReconSummary(
        long id,
        LocalDateTime runAt,
        String scope,
        String status,
        int mismatchCount,
        List<String> mismatchChecks) {
}
