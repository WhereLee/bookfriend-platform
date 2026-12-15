package com.bookfriend.foundation.payment.channel;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.common.resilience.CircuitBreaker;
import com.bookfriend.foundation.common.security.DevSecrets;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "bookfriend.payment.channel.mode", havingValue = "http",
        matchIfMissing = true)
public class HttpMockPaymentChannelClient implements PaymentChannelClient {

    private static final String CALLBACK_SECRET_MESSAGE =
            "生产环境必须设置 BOOKFRIEND_PAYMENT_CHANNEL_SECRET，禁止使用空白或开发占位值";

    private final JsonMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final String baseUrl;
    private final String secret;
    private final HttpClient http;
    private final Duration readTimeout;
    private final int maxAttempts;
    private final CircuitBreaker circuitBreaker;

    @Autowired
    public HttpMockPaymentChannelClient(
            JsonMapper json,
            MeterRegistry metrics,
            Clock clock,
            Environment environment,
            @Value("${bookfriend.payment.channel.base-url:http://mock-payment:8091}") String baseUrl,
            @Value("${bookfriend.payment.channel.secret:}") String secret,
            @Value("${bookfriend.payment.channel.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${bookfriend.payment.channel.read-timeout-ms:5000}") long readTimeoutMs,
            @Value("${bookfriend.payment.channel.max-attempts:2}") int maxAttempts,
            @Value("${bookfriend.payment.channel.circuit-window-size:20}") int circuitWindowSize,
            @Value("${bookfriend.payment.channel.circuit-failure-threshold:5}")
            int circuitFailureThreshold,
            @Value("${bookfriend.payment.channel.circuit-open-ms:30000}") long circuitOpenMs) {
        if (environment.matchesProfiles("prod") && DevSecrets.isPlaceholder(secret)) {
            throw new IllegalStateException(CALLBACK_SECRET_MESSAGE);
        }
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret;
        this.readTimeout = Duration.ofMillis(Math.max(100L, readTimeoutMs));
        this.maxAttempts = Math.max(1, maxAttempts);
        this.circuitBreaker = new CircuitBreaker(Math.max(1, circuitWindowSize),
                Math.max(1, circuitFailureThreshold), Math.max(0L, circuitOpenMs), clock);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(100L, connectTimeoutMs)))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public ChannelPayment createPayment(CreatePaymentCommand command) {
        return post("createPayment", "/channel/payments", command, ChannelPayment.class);
    }

    @Override
    public ChannelPayment confirmPayment(String channelPaymentNo, ConfirmPaymentCommand command) {
        String path = "/channel/payments/" + segment(channelPaymentNo) + "/confirm";
        return post("confirmPayment", path, command, ChannelPayment.class);
    }

    @Override
    public ChannelPayment queryPayment(String channelPaymentNo) {
        String path = "/channel/payments/" + segment(channelPaymentNo);
        return get("queryPayment", path, ChannelPayment.class, true);
    }

    @Override
    public ChannelPayment queryPaymentByMerchantNo(String merchantPaymentNo) {
        String path = "/channel/payments/by-merchant/" + segment(merchantPaymentNo);
        return get("queryPaymentByMerchantNo", path, ChannelPayment.class, true);
    }

    @Override
    public ChannelRefund createRefund(CreateRefundCommand command) {
        return post("createRefund", "/channel/refunds", command, ChannelRefund.class);
    }

    @Override
    public ChannelRefund queryRefund(String channelRefundNo) {
        String path = "/channel/refunds/" + segment(channelRefundNo);
        return get("queryRefund", path, ChannelRefund.class, true);
    }

    @Override
    public ChannelRefund queryRefundByMerchantNo(String merchantRefundNo) {
        String path = "/channel/refunds/by-merchant/" + segment(merchantRefundNo);
        return get("queryRefundByMerchantNo", path, ChannelRefund.class, true);
    }

    @Override
    public ChannelReconPage<ChannelPaymentSnapshot> reconPayments(long updatedAfterMillis,
                                                                  long afterId, int limit) {
        String path = "/channel/recon/payments?updatedAfterMillis=" + Math.max(0L, updatedAfterMillis)
                + "&afterId=" + Math.max(0L, afterId) + "&limit=" + Math.max(1, limit);
        PaymentReconResponse response = get("reconPayments", path, PaymentReconResponse.class, false);
        return new ChannelReconPage<>(response.items() == null ? List.of() : response.items(),
                response.nextAfterId());
    }

    @Override
    public ChannelReconPage<ChannelRefundSnapshot> reconRefunds(long updatedAfterMillis,
                                                                long afterId, int limit) {
        String path = "/channel/recon/refunds?updatedAfterMillis=" + Math.max(0L, updatedAfterMillis)
                + "&afterId=" + Math.max(0L, afterId) + "&limit=" + Math.max(1, limit);
        RefundReconResponse response = get("reconRefunds", path, RefundReconResponse.class, false);
        return new ChannelReconPage<>(response.items() == null ? List.of() : response.items(),
                response.nextAfterId());
    }

    @Override
    public ChannelReconPage<ChannelCallbackDeliverySnapshot> reconCallbacks(
            long updatedAfterMillis, long afterId, int limit) {
        String path = "/channel/recon/callbacks?updatedAfterMillis="
                + Math.max(0L, updatedAfterMillis) + "&afterId=" + Math.max(0L, afterId)
                + "&limit=" + Math.max(1, limit);
        CallbackReconResponse response = get("reconCallbacks", path, CallbackReconResponse.class,
                false);
        return new ChannelReconPage<>(response.items() == null ? List.of() : response.items(),
                response.nextAfterId());
    }

    private <T> T post(String operation, String path, Object body, Class<T> type) {
        byte[] payload = json.writeValueAsBytes(body);
        return execute(operation, "POST", path, payload, type, false);
    }

    private <T> T get(String operation, String path, Class<T> type, boolean notFoundAsNull) {
        return execute(operation, "GET", path, null, type, notFoundAsNull);
    }

    private <T> T execute(String operation, String method, String target, byte[] body,
                          Class<T> type, boolean notFoundAsNull) {
        if (!circuitBreaker.tryAcquire()) {
            metrics.counter("payment_channel_call_total", "operation", operation, "outcome",
                    "CIRCUIT_OPEN").increment();
            metrics.counter("payment_channel_unknown_total", "operation", operation).increment();
            throw new PaymentChannelException(PaymentChannelException.Kind.CIRCUIT_OPEN,
                    "支付渠道熔断中，请稍后重试", 0);
        }
        PaymentChannelException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpResponse<byte[]> response = send(method, target, body);
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    circuitBreaker.record(true);
                    metrics.counter("payment_channel_call_total", "operation", operation,
                            "outcome", "SUCCESS").increment();
                    return parse(operation, response.body(), type);
                }
                if (status == 404 && notFoundAsNull) {
                    circuitBreaker.record(true);
                    metrics.counter("payment_channel_call_total", "operation", operation,
                            "outcome", "SUCCESS").increment();
                    return null;
                }
                if (status >= 400 && status < 500) {
                    circuitBreaker.record(true);
                    metrics.counter("payment_channel_call_total", "operation", operation,
                            "outcome", "REJECTED").increment();
                    throw new PaymentChannelException(PaymentChannelException.Kind.REJECTED,
                            "支付渠道拒绝请求 status=" + status + " " + summarize(response.body()),
                            status);
                }
                last = new PaymentChannelException(PaymentChannelException.Kind.UNAVAILABLE,
                        "支付渠道返回异常状态 status=" + status, status);
            } catch (HttpTimeoutException timeout) {
                last = new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                        "支付渠道调用超时", 0, timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                last = new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                        "支付渠道调用被中断", 0, interrupted);
                break;
            } catch (IOException failure) {
                last = new PaymentChannelException(PaymentChannelException.Kind.UNAVAILABLE,
                        "支付渠道不可用: " + failure.getClass().getSimpleName(), 0, failure);
            } catch (PaymentChannelException rejected) {
                if (rejected.kind() == PaymentChannelException.Kind.REJECTED) {
                    throw rejected;
                }
                last = rejected;
            } catch (RuntimeException unexpected) {
                last = new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                        "支付渠道响应解析失败: " + unexpected.getClass().getSimpleName(), 0,
                        unexpected);
            }
            if (attempt < maxAttempts) {
                sleep(attempt * 100L);
            }
        }
        circuitBreaker.record(false);
        PaymentChannelException.Kind kind = last == null
                ? PaymentChannelException.Kind.UNKNOWN : last.kind();
        String outcome = switch (kind) {
            case TIMEOUT -> "TIMEOUT";
            case UNKNOWN -> "UNKNOWN";
            default -> "FAILED";
        };
        metrics.counter("payment_channel_call_total", "operation", operation, "outcome", outcome)
                .increment();
        metrics.counter("payment_channel_unknown_total", "operation", operation).increment();
        throw last == null ? new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                "支付渠道调用失败", 0) : last;
    }

    private HttpResponse<byte[]> send(String method, String target, byte[] body)
            throws IOException, InterruptedException {
        String timestamp = String.valueOf(Instant.now(clock).getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        byte[] payload = body == null ? new byte[0] : body;
        String signature = HmacSigner.sign(secret, method, target, timestamp, nonce, payload);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + target))
                .timeout(readTimeout)
                .header("Accept", "application/json")
                .header(PaymentChannelProtocol.TS_HEADER, timestamp)
                .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                .header(PaymentChannelProtocol.SIG_HEADER, signature);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(payload));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private <T> T parse(String operation, byte[] body, Class<T> type) {
        if (body == null || body.length == 0) {
            throw new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                    "支付渠道返回空响应", 0);
        }
        try {
            return json.readValue(body, type);
        } catch (RuntimeException error) {
            throw new PaymentChannelException(PaymentChannelException.Kind.UNKNOWN,
                    "支付渠道响应解析失败", 0, error);
        }
    }

    private static String summarize(byte[] body) {
        if (body == null || body.length == 0) {
            return "";
        }
        String text = new String(body, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim();
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    private static String segment(String value) {
        if (value == null || value.isBlank() || !value.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("非法的渠道单号");
        }
        return value;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public record PaymentReconResponse(List<ChannelPaymentSnapshot> items, Long nextAfterId) {
    }

    public record RefundReconResponse(List<ChannelRefundSnapshot> items, Long nextAfterId) {
    }

    public record CallbackReconResponse(List<ChannelCallbackDeliverySnapshot> items,
                                        Long nextAfterId) {
    }
}
