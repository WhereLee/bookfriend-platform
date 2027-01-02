package com.bookfriend.gateway.config;

public class Actuator {
    /**
     * AUTH-8 / OPS-12: Prometheus and metrics endpoints are authenticated by default. Flip this
     * to true only when the scrape path is isolated (private network); never in production.
     */
    private boolean publicMetrics = false;

    public boolean isPublicMetrics() {
        return publicMetrics;
    }

    public void setPublicMetrics(boolean publicMetrics) {
        this.publicMetrics = publicMetrics;
    }
}
