package com.bookfriend.foundation.core.recon;

import java.util.List;
import java.util.Map;

public record MockPayReconCheck(
        String name,
        boolean ok,
        Object actual,
        Object expected,
        List<Map<String, Object>> detail) {
}
