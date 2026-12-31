package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Notification settings ({@code bf.gateway.notify.*}). */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.notify")
public class NotifyProperties {

    /** Low-balance warning threshold on total available micros (default ¥1 = 1_000_000 micros). */
    @Min(1)
    private long lowBalanceMicros = 1_000_000L;

    public long getLowBalanceMicros() {
        return lowBalanceMicros;
    }

    public void setLowBalanceMicros(long lowBalanceMicros) {
        this.lowBalanceMicros = lowBalanceMicros;
    }
}
