package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.web.dto.ErrorResponse;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

@Component
@Order(-200)
public class ChannelHmacFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ChannelHmacFilter.class);
    private static final String CHANNEL_PREFIX = "/channel/";
    private static final String TEST_PREFIX = "/channel/test/";

    private final ChannelHmacVerifier verifier;
    private final ChannelNonceStore nonceStore;
    private final JsonMapper json;
    private final boolean testMode;

    @Autowired
    public ChannelHmacFilter(ChannelHmacVerifier verifier, ChannelNonceStore nonceStore,
                             JsonMapper json, ChannelProperties properties) {
        this(verifier, nonceStore, json, properties.isTestMode());
    }

    public ChannelHmacFilter(ChannelHmacVerifier verifier, ChannelNonceStore nonceStore,
                             JsonMapper json, boolean testMode) {
        this.verifier = verifier;
        this.nonceStore = nonceStore;
        this.json = json;
        this.testMode = testMode;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = decodePath(request.getRequestURI());
        if (!path.startsWith(CHANNEL_PREFIX)) {
            return true;
        }
        return !testMode && path.startsWith(TEST_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        byte[] body = request.getInputStream().readAllBytes();
        String timestamp = request.getHeader(PaymentChannelProtocol.TS_HEADER);
        String nonce = request.getHeader(PaymentChannelProtocol.NONCE_HEADER);
        String signature = request.getHeader(PaymentChannelProtocol.SIG_HEADER);
        String target = request.getRequestURI();
        if (request.getQueryString() != null) {
            target = target + "?" + request.getQueryString();
        }
        try {
            verifier.verify(request.getMethod(), target, timestamp, nonce, body, signature);
        } catch (ChannelHmacVerifier.InvalidSignatureException invalid) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                    invalid.getMessage());
            return;
        }
        try {
            if (!nonceStore.tryRegister(nonce)) {
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                        "渠道 nonce 重放");
                return;
            }
        } catch (RuntimeException unavailable) {
            log.warn("mockpay nonce store unavailable error={}",
                    unavailable.getClass().getSimpleName());
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "SERVICE_UNAVAILABLE", "渠道 nonce 存储不可用");
            return;
        }
        chain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private void writeError(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        byte[] payload = json.writeValueAsBytes(new ErrorResponse(code, message));
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(payload);
    }

    private static String decodePath(String raw) {
        if (raw == null || raw.indexOf('%') < 0) {
            return raw == null ? "" : raw;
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
