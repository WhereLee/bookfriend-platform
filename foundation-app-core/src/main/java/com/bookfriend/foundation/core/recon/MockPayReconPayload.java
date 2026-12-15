package com.bookfriend.foundation.core.recon;

import java.util.List;

public record MockPayReconPayload(
        String scope,
        String runAt,
        String cutoverAt,
        String cutoverSource,
        List<MockPayReconCheck> checks) {
}
