package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;

public record MockPayReconReportRow(
        long id,
        LocalDateTime runAt,
        String scope,
        String diffJson,
        String status) {
}
