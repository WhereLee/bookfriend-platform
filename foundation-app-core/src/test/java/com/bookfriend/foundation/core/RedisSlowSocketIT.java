package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.common.resilience.CircuitBreaker;
import com.bookfriend.foundation.common.resilience.RedisResilience;
import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import com.bookfriend.foundation.quota.service.PricingCache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(properties = {
        "bookfriend.redis-resilience.slow-threshold-ms=40",
        "bookfriend.redis-resilience.window-size=1",
        "bookfriend.redis-resilience.failure-threshold=1",
        "bookfriend.redis-resilience.open-millis=1000",
        "bookfriend.redis-resilience.max-concurrent=4",
        "bookfriend.mq.enabled=false"
})
@Testcontainers
class RedisSlowSocketIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-redis-socket-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:8.12.2")).withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PROXY_HOLDER.updateAndGet(existing -> existing != null
                ? existing : DelayProxy.start(REDIS.getMappedPort(6379), 1000));
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> PROXY_HOLDER.get().port());
        registry.add("spring.data.redis.timeout", () -> "250ms");
        registry.add("spring.data.redis.connect-timeout", () -> "250ms");
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    static final java.util.concurrent.atomic.AtomicReference<DelayProxy> PROXY_HOLDER =
            new java.util.concurrent.atomic.AtomicReference<>();

    @AfterAll
    static void stopProxy() {
        DelayProxy proxy = PROXY_HOLDER.get();
        if (proxy != null) {
            proxy.close();
        }
    }

    @Autowired
    private PricingCache pricingCache;

    @Autowired
    private PricingMapper pricingMapper;

    @Autowired
    private RedisResilience resilience;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private Clock clock;

    @Test
    void slowRedisTimeoutOpensCircuitAndFallsBackToDatabase() {
        DelayProxy proxy = PROXY_HOLDER.get();
        assertNotNull(proxy);
        LocalDateTime now = LocalDateTime.now(clock);

        long start = System.nanoTime();
        PricingRule first = pricingCache.findDefault(pricingMapper, now);
        long firstMs = (System.nanoTime() - start) / 1_000_000L;
        assertNotNull(first);
        assertTrue(firstMs < 1400, "slow Redis should time out near 250ms, took " + firstMs + "ms");
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("pricing"));
        assertTrue(counter("redis_resilience_degraded_total") >= 1.0);
        assertTrue(counter("redis_resilience_rejected_total") >= 1.0);

        long fastStart = System.nanoTime();
        PricingRule second = pricingCache.findDefault(pricingMapper, now);
        long fastMs = (System.nanoTime() - fastStart) / 1_000_000L;
        assertNotNull(second);
        assertTrue(fastMs < 150, "circuit-open call took " + fastMs + "ms");
        assertEquals(1.0, gauge("pricing"));

        proxy.delay(0);
        sleep(1300);
        PricingRule recovered = pricingCache.findDefault(pricingMapper, now);
        assertNotNull(recovered);
        assertEquals(CircuitBreaker.State.CLOSED, resilience.state("pricing"));
        assertEquals(0.0, gauge("pricing"));
    }

    private double counter(String name) {
        return metrics.find(name).counters().stream()
                .filter(item -> "pricing".equals(item.getId().getTag("component")))
                .mapToDouble(Counter::count).sum();
    }

    private double gauge(String component) {
        return metrics.find("redis_resilience_state").gauges().stream()
                .filter(item -> component.equals(item.getId().getTag("component")))
                .findFirst().orElseThrow().value();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    static final class DelayProxy implements AutoCloseable {

        private final ServerSocket server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final int targetPort;
        private final AtomicLong delayMs;
        private final Thread acceptor;

        private DelayProxy(ServerSocket server, int targetPort, long delayMs) {
            this.server = server;
            this.targetPort = targetPort;
            this.delayMs = new AtomicLong(delayMs);
            this.acceptor = new Thread(this::acceptLoop, "slow-redis-proxy-accept");
            this.acceptor.setDaemon(true);
            this.acceptor.start();
        }

        static DelayProxy start(int targetPort, long delayMs) {
            try {
                return new DelayProxy(new ServerSocket(0, 50,
                        InetAddress.getByName("127.0.0.1")), targetPort, delayMs);
            } catch (IOException error) {
                throw new IllegalStateException("cannot start delay proxy", error);
            }
        }

        int port() {
            return server.getLocalPort();
        }

        void delay(long delayMs) {
            this.delayMs.set(delayMs);
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    pool.submit(() -> handle(client));
                } catch (IOException error) {
                    if (!server.isClosed()) {
                        break;
                    }
                }
            }
        }

        private void handle(Socket client) {
            try (Socket clientSocket = client; Socket upstream = new Socket("127.0.0.1", targetPort)) {
                pool.submit(() -> copy(clientSocket, upstream));
                copy(upstream, clientSocket);
            } catch (IOException ignored) {
                // Client timeouts or socket closes are expected during fault injection.
            }
        }

        private void copy(Socket source, Socket target) {
            try {
                InputStream input = source.getInputStream();
                OutputStream output = target.getOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    long currentDelay = delayMs.get();
                    if (currentDelay > 0) {
                        sleep(currentDelay);
                    }
                    output.write(buffer, 0, read);
                    output.flush();
                }
            } catch (IOException ignored) {
                // Connection closed after timeout.
            }
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // Closing best effort only.
            }
            pool.shutdownNow();
        }
    }
}
