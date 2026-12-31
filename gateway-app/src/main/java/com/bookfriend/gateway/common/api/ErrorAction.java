package com.bookfriend.gateway.common.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

/** Optional machine-readable next step attached to actionable error codes (402/429). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorAction(String type, List<String> productCodes, List<String> planCodes, Instant at) {

    public static ErrorAction topUp(List<String> productCodes) {
        return new ErrorAction("TOP_UP", List.copyOf(productCodes), null, null);
    }

    public static ErrorAction upgrade(List<String> planCodes) {
        return new ErrorAction("UPGRADE", null, List.copyOf(planCodes), null);
    }

    public static ErrorAction waitReset(Instant at) {
        return new ErrorAction("WAIT_RESET", null, null, at);
    }
}
