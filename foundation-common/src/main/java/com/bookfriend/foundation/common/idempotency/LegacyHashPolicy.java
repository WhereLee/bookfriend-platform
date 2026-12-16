package com.bookfriend.foundation.common.idempotency;

import jakarta.annotation.PostConstruct;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class LegacyHashPolicy {

    private static final Logger log = LoggerFactory.getLogger(LegacyHashPolicy.class);

    private final LocalDateTime cutoff;

    public LegacyHashPolicy(
            @Value("${bookfriend.idempotency.legacy-null-grace-until:}") String configuredCutoff) {
        if (configuredCutoff == null || configuredCutoff.isBlank()) {
            this.cutoff = null;
            return;
        }
        try {
            this.cutoff = LocalDateTime.parse(configuredCutoff.trim());
        } catch (DateTimeParseException error) {
            throw new IllegalStateException(
                    "bookfriend.idempotency.legacy-null-grace-until 必须是 ISO LocalDateTime", error);
        }
    }

    @PostConstruct
    void logPolicy() {
        if (cutoff == null) {
            log.warn("legacy null request_hash replay disabled: no grace cutoff configured");
        } else {
            log.info("legacy null request_hash replay allowed until {}", cutoff);
        }
    }

    public boolean allowsNullHash(LocalDateTime now) {
        return cutoff != null && now.isBefore(cutoff);
    }

    public LocalDateTime cutoff() {
        return cutoff;
    }

    public boolean configured() {
        return cutoff != null;
    }
}
