package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.upstream.UpstreamProperties;
import jakarta.servlet.ServletOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Watches one SSE response: forwards raw bytes under a {@link ReentrantLock} (no carrier pinning
 * on virtual threads), emits keep-alive comments on idle write periods, and closes the upstream
 * stream on read-idle or max-duration breaches.
 */
final class StreamMonitor implements AutoCloseable {

    private static final byte[] HEARTBEAT_EVENT = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);
    private static final ScheduledExecutorService WATCHDOG_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "bf-stream-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    private final ServletOutputStream out;
    private final InputStream upstreamBody;
    private final long startedNanos;
    private final long heartbeatNanos;
    private final long readIdleNanos;
    private final long maxDurationNanos;
    private final ReentrantLock writeLock = new ReentrantLock();
    private volatile long lastWriteNanos;
    private volatile long lastReadNanos;
    private volatile boolean finished;
    private volatile boolean idleTimedOut;
    private volatile boolean maxDurationExceeded;
    private volatile boolean clientWriteFailed;
    private ScheduledFuture<?> task;

    StreamMonitor(
            ServletOutputStream out,
            InputStream upstreamBody,
            long startedNanos,
            GatewayProperties props,
            UpstreamProperties upstreamProps) {
        this.out = out;
        this.upstreamBody = upstreamBody;
        this.startedNanos = startedNanos;
        this.heartbeatNanos = TimeUnit.SECONDS.toNanos(props.getStream().getHeartbeatIntervalSeconds());
        this.readIdleNanos = TimeUnit.MILLISECONDS.toNanos(upstreamProps.getReadIdleTimeoutMs());
        this.maxDurationNanos = TimeUnit.SECONDS.toNanos(props.getStream().getMaxDurationSeconds());
        long now = System.nanoTime();
        this.lastWriteNanos = now;
        this.lastReadNanos = now;
    }

    void start() {
        task = WATCHDOG_SCHEDULER.scheduleAtFixedRate(this::tick, 200, 200, TimeUnit.MILLISECONDS);
    }

    void touchRead() {
        lastReadNanos = System.nanoTime();
    }

    void write(byte[] event) throws IOException {
        writeLock.lock();
        try {
            out.write(event);
            out.flush();
            lastWriteNanos = System.nanoTime();
        } catch (IOException e) {
            // MONEY-5: any write failure means the client is gone; flag it before rethrowing so
            // the terminal status is CLIENT_CANCELLED rather than UPSTREAM_FAILED.
            clientWriteFailed = true;
            throw e;
        } finally {
            writeLock.unlock();
        }
    }

    boolean idleTimedOut() {
        return idleTimedOut;
    }

    boolean maxDurationExceeded() {
        return maxDurationExceeded;
    }

    boolean clientWriteFailed() {
        return clientWriteFailed;
    }

    private void tick() {
        if (finished) {
            return;
        }
        long now = System.nanoTime();
        if (now - startedNanos > maxDurationNanos) {
            maxDurationExceeded = true;
            closeUpstream();
            return;
        }
        if (now - lastReadNanos > readIdleNanos) {
            idleTimedOut = true;
            closeUpstream();
            return;
        }
        if (now - lastWriteNanos >= heartbeatNanos) {
            if (!writeLock.tryLock()) {
                return;
            }
            try {
                if (finished || System.nanoTime() - lastWriteNanos < heartbeatNanos) {
                    return;
                }
                out.write(HEARTBEAT_EVENT);
                out.flush();
                lastWriteNanos = System.nanoTime();
            } catch (IOException e) {
                clientWriteFailed = true;
                closeUpstream();
            } finally {
                writeLock.unlock();
            }
        }
    }

    private void closeUpstream() {
        try {
            upstreamBody.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    @Override
    public void close() {
        finished = true;
        if (task != null) {
            task.cancel(false);
        }
        closeUpstream();
    }
}
