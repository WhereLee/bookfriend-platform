package com.bookfriend.gateway.gateway.upstream;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Upstream forwarding timeouts, retry budget and circuit-breaker settings ({@code bf.gateway.upstream.*}). */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.upstream")
public class UpstreamProperties {

    @Min(100)
    private int connectTimeoutMs = 3000;

    @Min(100)
    private int firstByteTimeoutMs = 60000;

    @Min(100)
    private int readIdleTimeoutMs = 120000;

    @Min(0)
    private int retryMaxAttempts = 1;

    @Min(2)
    private int circuitBreakerSlidingWindowSize = 10;

    @Min(1)
    private int circuitBreakerMinimumNumberOfCalls = 5;

    @Min(1)
    private int circuitBreakerFailureRateThreshold = 50;

    @Min(100)
    private long circuitBreakerWaitDurationMs = 10000;

    @Min(1)
    private int circuitBreakerPermittedHalfOpenCalls = 2;

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getFirstByteTimeoutMs() {
        return firstByteTimeoutMs;
    }

    public void setFirstByteTimeoutMs(int firstByteTimeoutMs) {
        this.firstByteTimeoutMs = firstByteTimeoutMs;
    }

    public int getReadIdleTimeoutMs() {
        return readIdleTimeoutMs;
    }

    public void setReadIdleTimeoutMs(int readIdleTimeoutMs) {
        this.readIdleTimeoutMs = readIdleTimeoutMs;
    }

    public int getRetryMaxAttempts() {
        return retryMaxAttempts;
    }

    public void setRetryMaxAttempts(int retryMaxAttempts) {
        this.retryMaxAttempts = retryMaxAttempts;
    }

    public int getCircuitBreakerSlidingWindowSize() {
        return circuitBreakerSlidingWindowSize;
    }

    public void setCircuitBreakerSlidingWindowSize(int circuitBreakerSlidingWindowSize) {
        this.circuitBreakerSlidingWindowSize = circuitBreakerSlidingWindowSize;
    }

    public int getCircuitBreakerMinimumNumberOfCalls() {
        return circuitBreakerMinimumNumberOfCalls;
    }

    public void setCircuitBreakerMinimumNumberOfCalls(int circuitBreakerMinimumNumberOfCalls) {
        this.circuitBreakerMinimumNumberOfCalls = circuitBreakerMinimumNumberOfCalls;
    }

    public int getCircuitBreakerFailureRateThreshold() {
        return circuitBreakerFailureRateThreshold;
    }

    public void setCircuitBreakerFailureRateThreshold(int circuitBreakerFailureRateThreshold) {
        this.circuitBreakerFailureRateThreshold = circuitBreakerFailureRateThreshold;
    }

    public long getCircuitBreakerWaitDurationMs() {
        return circuitBreakerWaitDurationMs;
    }

    public void setCircuitBreakerWaitDurationMs(long circuitBreakerWaitDurationMs) {
        this.circuitBreakerWaitDurationMs = circuitBreakerWaitDurationMs;
    }

    public int getCircuitBreakerPermittedHalfOpenCalls() {
        return circuitBreakerPermittedHalfOpenCalls;
    }

    public void setCircuitBreakerPermittedHalfOpenCalls(int circuitBreakerPermittedHalfOpenCalls) {
        this.circuitBreakerPermittedHalfOpenCalls = circuitBreakerPermittedHalfOpenCalls;
    }
}
