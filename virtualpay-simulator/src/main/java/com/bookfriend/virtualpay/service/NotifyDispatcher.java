package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.crypto.Rsa2Signer;
import com.bookfriend.virtualpay.metrics.VpMetrics;
import com.bookfriend.virtualpay.repo.NotifyTaskRepository;
import com.bookfriend.virtualpay.repo.VpNotifyTask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Delivers callbacks with RSA2 platform signatures and the configured backoff schedule; a task
 * moves to DEAD after {@code max-attempts} failures (operator resend re-queues it).
 */
@Service
public class NotifyDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotifyDispatcher.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final String HEADER_KID = "X-VP-Kid";
    private static final String HEADER_TIMESTAMP = "X-VP-Timestamp";
    private static final String HEADER_NONCE = "X-VP-Nonce";
    private static final String HEADER_SIGNATURE = "X-VP-Signature";

    private final NotifyTaskRepository notifyTaskRepository;
    private final KeyMaterialService keyMaterialService;
    private final VirtualPayProperties properties;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final VpMetrics metrics;
    private final Clock clock;

    public NotifyDispatcher(
            NotifyTaskRepository notifyTaskRepository,
            KeyMaterialService keyMaterialService,
            VirtualPayProperties properties,
            HttpClient httpClient,
            ObjectMapper objectMapper,
            VpMetrics metrics,
            Clock clock) {
        this.notifyTaskRepository = notifyTaskRepository;
        this.keyMaterialService = keyMaterialService;
        this.properties = properties;
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${bf.virtualpay.notify.interval-ms:1000}")
    public void scheduledDispatch() {
        if (properties.getNotify().isEnabled()) {
            dispatchDue();
        }
    }

    /** Attempts every due callback once; returns the number of tasks processed. */
    public int dispatchDue() {
        Instant now = clock.instant();
        List<VpNotifyTask> due =
                notifyTaskRepository.listDue(now, properties.getNotify().getBatchSize());
        for (VpNotifyTask task : due) {
            dispatch(task);
        }
        return due.size();
    }

    private void dispatch(VpNotifyTask task) {
        Instant now = clock.instant();
        Integer httpStatus = null;
        String responseBody = null;
        boolean delivered = false;
        try {
            String timestamp = String.valueOf(now.toEpochMilli());
            String nonce = randomHex(16);
            String signContent = timestamp + "\n" + nonce + "\n" + task.payloadJson();
            String signature = Rsa2Signer.sign(signContent, keyMaterialService.platformPrivateKey());
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(task.notifyUrl()))
                    .timeout(Duration.ofMillis(properties.getNotify().getRequestTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .header(HEADER_KID, keyMaterialService.platformKid())
                    .header(HEADER_TIMESTAMP, timestamp)
                    .header(HEADER_NONCE, nonce)
                    .header(HEADER_SIGNATURE, signature)
                    .POST(HttpRequest.BodyPublishers.ofString(task.payloadJson(), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            httpStatus = response.statusCode();
            responseBody = response.body();
            delivered = httpStatus == 200 && isSuccessAck(responseBody);
        } catch (IOException e) {
            responseBody = e.getClass().getSimpleName();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            responseBody = "interrupted";
        }
        if (delivered) {
            notifyTaskRepository.markSuccess(task.id(), httpStatus, responseBody, now);
            metrics.notifyDelivered();
            log.info(
                    "virtualpay callback delivered",
                    StructuredArguments.kv("event", "vp_notify_delivered"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("notifyId", task.notifyId()),
                    StructuredArguments.kv("eventType", task.eventType()),
                    StructuredArguments.kv("attempt", task.attempts() + 1));
            return;
        }
        int attempts = task.attempts() + 1;
        if (attempts >= task.maxAttempts()) {
            notifyTaskRepository.markRetry(task.id(), attempts, VpNotifyTask.DEAD, now, httpStatus, responseBody, now);
            metrics.notifyDead();
            log.warn(
                    "virtualpay callback dead",
                    StructuredArguments.kv("event", "vp_notify_dead"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("notifyId", task.notifyId()),
                    StructuredArguments.kv("eventType", task.eventType()),
                    StructuredArguments.kv("attempts", attempts),
                    StructuredArguments.kv("httpStatus", httpStatus));
        } else {
            List<Long> schedule = properties.getNotify().getRetryScheduleSeconds();
            long delaySeconds = schedule.get(Math.min(attempts - 1, schedule.size() - 1));
            notifyTaskRepository.markRetry(
                    task.id(),
                    attempts,
                    VpNotifyTask.PENDING,
                    now.plusSeconds(delaySeconds),
                    httpStatus,
                    responseBody,
                    now);
            log.warn(
                    "virtualpay callback retry scheduled",
                    StructuredArguments.kv("event", "vp_notify_retry"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("notifyId", task.notifyId()),
                    StructuredArguments.kv("eventType", task.eventType()),
                    StructuredArguments.kv("attempts", attempts),
                    StructuredArguments.kv("delaySeconds", delaySeconds),
                    StructuredArguments.kv("httpStatus", httpStatus));
        }
    }

    private boolean isSuccessAck(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            return root != null && "SUCCESS".equals(root.path("code").asText());
        } catch (IOException e) {
            return false;
        }
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HEX.formatHex(buffer);
    }
}
