package com.bookfriend.foundation.common.resilience;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;

public final class CircuitBreaker {

    public enum State {
        CLOSED, OPEN, HALF_OPEN
    }

    private final int windowSize;
    private final int failureThreshold;
    private final long openMillis;
    private final Clock clock;
    private final Deque<Boolean> outcomes = new ArrayDeque<>();
    private State state = State.CLOSED;
    private long openedAtMillis;
    private boolean trialInFlight;

    public CircuitBreaker(int windowSize, int failureThreshold, long openMillis, Clock clock) {
        if (windowSize < 1 || failureThreshold < 1 || openMillis < 0) {
            throw new IllegalArgumentException("circuit breaker parameters invalid");
        }
        this.windowSize = windowSize;
        this.failureThreshold = Math.min(failureThreshold, windowSize);
        this.openMillis = openMillis;
        this.clock = clock;
    }

    public synchronized boolean tryAcquire() {
        long now = clock.millis();
        if (state == State.OPEN) {
            if (now - openedAtMillis < openMillis) {
                return false;
            }
            state = State.HALF_OPEN;
            trialInFlight = true;
            return true;
        }
        if (state == State.HALF_OPEN) {
            if (trialInFlight) {
                return false;
            }
            trialInFlight = true;
            return true;
        }
        return true;
    }

    public synchronized void record(boolean success) {
        if (state == State.HALF_OPEN) {
            trialInFlight = false;
            if (success) {
                state = State.CLOSED;
                outcomes.clear();
            } else {
                state = State.OPEN;
                openedAtMillis = clock.millis();
            }
            return;
        }
        if (state == State.OPEN) {
            return;
        }
        outcomes.addLast(success);
        while (outcomes.size() > windowSize) {
            outcomes.removeFirst();
        }
        int failures = 0;
        for (Boolean outcome : outcomes) {
            if (!outcome) {
                failures++;
            }
        }
        if (outcomes.size() >= windowSize && failures >= failureThreshold) {
            state = State.OPEN;
            openedAtMillis = clock.millis();
        }
    }

    public synchronized State state() {
        if (state == State.OPEN && clock.millis() - openedAtMillis >= openMillis) {
            return State.HALF_OPEN;
        }
        return state;
    }

    public synchronized void reset() {
        state = State.CLOSED;
        outcomes.clear();
        trialInFlight = false;
    }
}
