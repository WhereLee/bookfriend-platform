package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.common.security.DevSecrets;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(-200)
public class InternalHmacFilter extends OncePerRequestFilter {

    public static final String TS_HEADER = "X-Bookfriend-Timestamp";
    public static final String NONCE_HEADER = "X-Bookfriend-Nonce";
    public static final String SIG_HEADER = "X-Bookfriend-Signature";

    private final String secret;
    private final boolean enforced;
    private final boolean localDirectPass;
    private final InternalNonceStore nonceStore;

    @Autowired
    public InternalHmacFilter(@Value("${bookfriend.internal.secret:}") String secret,
                              Environment environment,
                              ObjectProvider<InternalNonceStore> nonceStores) {
        this(secret, environment, nonceStores.getIfAvailable(LocalNonceStore::new));
    }

    public InternalHmacFilter(String secret, Environment environment) {
        this(secret, environment, new LocalNonceStore());
    }

    public InternalHmacFilter(String secret, Environment environment, InternalNonceStore store) {
        this.secret = secret == null ? "" : secret;
        this.enforced = !this.secret.isBlank();
        if (environment.matchesProfiles("prod") && DevSecrets.isPlaceholder(this.secret)) {
            throw new IllegalStateException(
                    "生产环境必须设置 BOOKFRIEND_INTERNAL_AUTH_SECRET，禁止使用空白或开发占位值"
                            + "（dev-secret/change-me/dev-only*）");
        }
        this.localDirectPass = !enforced && environment.matchesProfiles("local");
        this.nonceStore = store;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {

        return !decodePath(request.getRequestURI()).startsWith("/internal/")
                || "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    private static String decodePath(String raw) {
        if (raw.indexOf('%') < 0) {
            return raw;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%' && i + 2 < raw.length()) {
                int high = Character.digit(raw.charAt(i + 1), 16);
                int low = Character.digit(raw.charAt(i + 2), 16);
                if (high >= 0 && low >= 0) {
                    out.write((high << 4) | low);
                    i += 2;
                    continue;
                }
            }
            out.write((byte) c);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!enforced) {
            if (!localDirectPass) {
                rejectUnconfigured(response, request);
                return;
            }
            chain.doFilter(request, response);
            return;
        }
        byte[] body = request.getInputStream().readAllBytes();
        boolean verified;
        try {
            verified = verified(request, body);
        } catch (NonceStoreUnavailableException unavailable) {
            rejectUnavailable(response, request);
            return;
        }
        if (!verified) {
            reject(response, request);
            return;
        }
        chain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private boolean verified(HttpServletRequest request, byte[] body) {
        String timestamp = request.getHeader(TS_HEADER);
        String nonce = request.getHeader(NONCE_HEADER);
        String signature = request.getHeader(SIG_HEADER);
        if (timestamp == null || nonce == null || nonce.length() < 16 || signature == null) {
            return false;
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException error) {
            return false;
        }
        if (Math.abs(Instant.now().getEpochSecond() - ts) > 300) {
            return false;
        }
        String target = request.getRequestURI();
        if (request.getQueryString() != null) {
            target = target + "?" + request.getQueryString();
        }
        if (!com.bookfriend.foundation.common.HmacSigner.verify(secret, request.getMethod(), target,
                timestamp, nonce, body, signature)) {
            return false;
        }
        try {
            return nonceStore.tryRegister(nonce);
        } catch (RuntimeException storeFailure) {
            throw new NonceStoreUnavailableException(storeFailure);
        }
    }

    private static void reject(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        writeError(response, request, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                "内部签名校验失败", "");
    }

    private static void rejectUnconfigured(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        writeError(response, request, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                "内部鉴权密钥未配置，非 local profile 禁止 /internal 直通",
                "dev 本地直通仅限 local profile；请设置 BOOKFRIEND_INTERNAL_AUTH_SECRET");
    }

    private static void rejectUnavailable(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        writeError(response, request, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE", "内部鉴权 nonce 存储不可用", "");
    }

    private static void writeError(HttpServletResponse response, HttpServletRequest request,
                                   int status, String code, String message, String detail)
            throws IOException {
        String requestId = request.getHeader("X-Request-Id");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\","
                + "\"detail\":\"" + detail + "\",\"request_id\":\"" + requestId + "\"}");
    }

    private static final class NonceStoreUnavailableException extends RuntimeException {
        NonceStoreUnavailableException(Throwable cause) {
            super(cause);
        }
    }

    private static final class LocalNonceStore implements InternalNonceStore {
        private final Map<String, Long> nonces = new ConcurrentHashMap<>();

        @Override
        public boolean tryRegister(String nonce) {
            long now = Instant.now().getEpochSecond();
            if (nonces.size() > 10_000) {
                nonces.entrySet().removeIf(entry -> now - entry.getValue() > 600);
            }
            return nonces.putIfAbsent(nonce, now) == null;
        }
    }

    static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream source = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return source.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public int read() {
                    return source.read();
                }

                @Override
                public int read(byte[] target, int offset, int length) {
                    return source.read(target, offset, length);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
