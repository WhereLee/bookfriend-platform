package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.HmacSigner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class GatewayProxyController {

    private static final Logger log = LoggerFactory.getLogger(GatewayProxyController.class);
    private static final long MAX_BODY_BYTES = 85L * 1024 * 1024;
    private static final Pattern BOOK_SESSIONS = Pattern.compile("^/api/harness/books/(\\d+)/sessions/?$");
    private static final Pattern SESSION_ROUTE = Pattern.compile("^/api/harness/sessions/([^/]+)(/.*)?$");
    private static final Pattern SESSION_LEGACY = Pattern.compile("^/api/sessions/([^/]+)(/.*)?$");
    private static final Pattern BOOK_ROUTE = Pattern.compile("^/api/books/(\\d+)(/.*)?$");

    private final GatewayUpstream upstream;
    private final CoreInternalClient core;
    private final JsonMapper json;
    private final String pythonBaseUrl;
    private final String commerceBaseUrl;
    private final String contextSecret;

    private final boolean pythonForwardBlocked;

    public GatewayProxyController(GatewayUpstream upstream, CoreInternalClient core, JsonMapper json,
                                  org.springframework.core.env.Environment environment,
                                  @Value("${bookfriend.gateway.python-base-url:http://python-ai:8000}") String pythonBaseUrl,
                                  @Value("${bookfriend.gateway.commerce-base-url:http://commerce-core:8081}") String commerceBaseUrl,
                                  @Value("${bookfriend.gateway.context-secret:}") String contextSecret) {
        this.upstream = upstream;
        this.core = core;
        this.json = json;
        this.pythonBaseUrl = trimTrailingSlash(pythonBaseUrl);
        this.commerceBaseUrl = trimTrailingSlash(commerceBaseUrl);
        this.contextSecret = contextSecret;
        this.pythonForwardBlocked = (contextSecret == null || contextSecret.isBlank())
                && !environment.matchesProfiles("local");
    }

    @RequestMapping("/commerce/**")
    public void commerce(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String stripped = request.getRequestURI().substring("/commerce".length());
        String corePath = stripped.startsWith("/api") ? stripped : "/api" + stripped;
        forward(commerceBaseUrl, corePath + query(request), request, response, null);
    }

    @RequestMapping("/api/auth/**")
    public void auth(HttpServletRequest request, HttpServletResponse response) throws IOException {
        forward(commerceBaseUrl, request.getRequestURI() + query(request), request, response, null);
    }

    @RequestMapping("/api/**")
    public void api(HttpServletRequest request, HttpServletResponse response,
                    @AuthenticationPrincipal Jwt jwt) throws IOException {

        String rawPath = request.getRequestURI();
        String path = decodePath(rawPath);
        if ("POST".equalsIgnoreCase(request.getMethod())
                && (path.matches("/api/books/?") || path.matches("/api/books/[^/]+/replace/?"))) {
            writeError(response, HttpServletResponse.SC_GONE, "USE_COMMERCE_UPLOAD", "上传入口已迁移",
                    "请使用 /commerce/catalog/books 上传", GatewaySecurityConfig.requestId(request));
            return;
        }
        if (isWebSocketUpgrade(request)) {
            writeError(response, HttpServletResponse.SC_NOT_IMPLEMENTED, "UNAVAILABLE", "WS 代理未启用",
                    "mux 隧道仅支持 /api/remote.mux（ticket 鉴权）", GatewaySecurityConfig.requestId(request));
            return;
        }
        if (pythonForwardBlocked) {

            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "UNAVAILABLE",
                    "网关未配置内部密钥，禁止转发 Python",
                    "dev 本地直通仅限 local profile；请设置 BOOKFRIEND_INTERNAL_AUTH_SECRET",
                    GatewaySecurityConfig.requestId(request));
            return;
        }
        long userId = subjectOf(jwt, response, request);
        if (userId < 0) {
            return;
        }
        Matcher bookSessions = BOOK_SESSIONS.matcher(path);
        if (bookSessions.matches()) {
            long bookId = Long.parseLong(bookSessions.group(1));
            if (!requireBookOwner(userId, bookId, request, response)) {
                return;
            }
            if ("POST".equalsIgnoreCase(request.getMethod())) {
                createSession(bookId, userId, request, response, jwt);
            } else {
                forward(pythonBaseUrl, rawPath + query(request), request, response, contextHeaders(jwt));
            }
            return;
        }
        Matcher session = SESSION_ROUTE.matcher(path);
        if (session.matches()) {
            String sessionId = session.group(1);
            if (!requireSessionOwner(userId, sessionId, request, response)) {
                return;
            }
            if ("DELETE".equalsIgnoreCase(request.getMethod())
                    && session.group(2) == null) {
                deleteSession(userId, sessionId, request, response, jwt);
            } else {
                forward(pythonBaseUrl, rawPath + query(request), request, response, contextHeaders(jwt));
            }
            return;
        }
        Matcher legacySession = SESSION_LEGACY.matcher(path);
        if (legacySession.matches()) {
            if (!requireSessionOwner(userId, legacySession.group(1), request, response)) {
                return;
            }
            forward(pythonBaseUrl, rawPath + query(request), request, response, contextHeaders(jwt));
            return;
        }
        Matcher book = BOOK_ROUTE.matcher(path);
        if (book.matches()) {
            if (!requireBookOwner(userId, Long.parseLong(book.group(1)), request, response)) {
                return;
            }
        }
        forward(pythonBaseUrl, rawPath + query(request), request, response, contextHeaders(jwt));
    }

    private void createSession(long bookId, long userId, HttpServletRequest request,
                               HttpServletResponse response, Jwt jwt) throws IOException {
        String requestId = GatewaySecurityConfig.requestId(request);
        HttpResponse<byte[]> result = forwardCaptured(pythonBaseUrl, request.getRequestURI() + query(request),
                request, response, contextHeaders(jwt));
        if (result == null) {
            return;
        }
        if (result.statusCode() / 100 == 2) {
            String sessionId = sessionIdOf(result.body());
            if (sessionId == null) {
                writeError(response, HttpServletResponse.SC_BAD_GATEWAY, "UPSTREAM_ERROR",
                        "会话响应缺少 id", "", requestId);
                return;
            }
            try {
                core.registerSession(userId, sessionId, bookId);
            } catch (RuntimeException failure) {
                cleanupSession(sessionId, contextHeaders(jwt));
                writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "UNAVAILABLE",
                        "会话归属登记失败", failure.getMessage(), requestId);
                return;
            }
        }
        writeResult(response, result, requestId);
    }

    private void deleteSession(long userId, String sessionId, HttpServletRequest request,
                               HttpServletResponse response, Jwt jwt) throws IOException {
        String requestId = GatewaySecurityConfig.requestId(request);
        HttpResponse<byte[]> result = forwardCaptured(pythonBaseUrl, request.getRequestURI() + query(request),
                request, response, contextHeaders(jwt));
        if (result == null) {
            return;
        }
        if (result.statusCode() == 200 || result.statusCode() == 404) {
            try {
                core.removeSession(userId, sessionId);
            } catch (RuntimeException failure) {
                log.warn("session owner cleanup failed session={} request_id={}", sessionId, requestId, failure);
            }
        }
        writeResult(response, result, requestId);
    }

    private void cleanupSession(String sessionId, Map<String, String> headers) {
        try {
            String target = "/api/harness/sessions/" + sessionId;
            Map<String, String> signed = new LinkedHashMap<>(headers);
            appendSignature(signed, "DELETE", target, new byte[0]);
            upstream.send(pythonBaseUrl, target, "DELETE", signed, new byte[0]);
        } catch (Exception failure) {
            log.warn("orphan session cleanup failed session={}", sessionId, failure);
        }
    }

    private boolean requireBookOwner(long userId, long bookId, HttpServletRequest request,
                                     HttpServletResponse response) throws IOException {
        try {
            CoreInternalClient.BookOwner owner = core.bookOwner(bookId);
            if (!owner.exists() || owner.ownerUserId() == null || owner.ownerUserId() != userId) {
                writeError(response, HttpServletResponse.SC_NOT_FOUND, "NOT_FOUND",
                        "书不存在", "", GatewaySecurityConfig.requestId(request));
                return false;
            }
            return true;
        } catch (CoreInternalClient.CoreUnavailableException unavailable) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "UNAVAILABLE",
                    "归属服务不可用", unavailable.getMessage(), GatewaySecurityConfig.requestId(request));
            return false;
        }
    }

    private boolean requireSessionOwner(long userId, String sessionId, HttpServletRequest request,
                                        HttpServletResponse response) throws IOException {
        try {
            CoreInternalClient.SessionOwner owner = core.sessionOwner(sessionId);
            if (!owner.owned() || owner.userId() == null || owner.userId() != userId) {
                writeError(response, HttpServletResponse.SC_NOT_FOUND, "NOT_FOUND",
                        "会话不存在", "", GatewaySecurityConfig.requestId(request));
                return false;
            }
            return true;
        } catch (CoreInternalClient.CoreUnavailableException unavailable) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "UNAVAILABLE",
                    "归属服务不可用", unavailable.getMessage(), GatewaySecurityConfig.requestId(request));
            return false;
        }
    }

    private HttpResponse<byte[]> forwardCaptured(String baseUrl, String pathAndQuery,
                                                 HttpServletRequest request, HttpServletResponse response,
                                                 Map<String, String> extraHeaders) throws IOException {
        String requestId = GatewaySecurityConfig.requestId(request);
        byte[] body = readBody(request, response, requestId);
        if (body == null) {
            return null;
        }
        try {
            Map<String, String> headers = new LinkedHashMap<>();
            if (extraHeaders != null) {
                headers.putAll(extraHeaders);
            }
            headers.put("X-Request-Id", requestId);
            return upstream.send(baseUrl, pathAndQuery, request.getMethod(),
                    upstreamHeaders(request, body, headers), body);
        } catch (IllegalArgumentException invalidTarget) {

            writeError(response, HttpServletResponse.SC_BAD_REQUEST, "BAD_REQUEST",
                    "请求路径非法", "", requestId);
        } catch (HttpTimeoutException timeout) {
            writeError(response, HttpServletResponse.SC_GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT",
                    "上游超时", timeout.getMessage(), requestId);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            writeError(response, HttpServletResponse.SC_BAD_GATEWAY, "UPSTREAM_ERROR",
                    "上游调用被中断", "", requestId);
        } catch (IOException failure) {
            writeError(response, HttpServletResponse.SC_BAD_GATEWAY, "UPSTREAM_ERROR",
                    "上游不可用", failure.getMessage(), requestId);
        }
        return null;
    }

    private byte[] readBody(HttpServletRequest request, HttpServletResponse response,
                            String requestId) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > MAX_BODY_BYTES) {
            writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "UPLOAD_TOO_LARGE",
                    "请求体过大", "", requestId);
            return null;
        }
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(8192);
        byte[] chunk = new byte[8192];
        long total = 0;
        int read;
        while ((read = request.getInputStream().read(chunk)) != -1) {
            total += read;
            if (total > MAX_BODY_BYTES) {
                writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "UPLOAD_TOO_LARGE",
                        "请求体过大", "", requestId);
                return null;
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private void forward(String baseUrl, String pathAndQuery, HttpServletRequest request,
                         HttpServletResponse response, Map<String, String> extraHeaders) throws IOException {
        String requestId = GatewaySecurityConfig.requestId(request);
        HttpResponse<byte[]> result = forwardCaptured(baseUrl, pathAndQuery, request, response, extraHeaders);
        if (result == null) {
            return;
        }
        writeResult(response, result, requestId);
    }

    private static void writeResult(HttpServletResponse response, HttpResponse<byte[]> result,
                                    String requestId) throws IOException {
        response.setStatus(result.statusCode());
        result.headers().firstValue("Content-Type")
                .ifPresent(value -> response.setContentType(value));
        response.setHeader("X-Request-Id", requestId);
        result.headers().firstValue("Retry-After")
                .ifPresent(value -> response.setHeader("Retry-After", value));
        if (result.statusCode() >= 400) {
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(GatewayErrors.wrap(result.statusCode(), result.body(), requestId));
        } else {
            response.getOutputStream().write(result.body());
        }
    }

    private Map<String, String> proxyHeaders(HttpServletRequest request, Map<String, String> extraHeaders) {
        Map<String, String> headers = new LinkedHashMap<>();
        copyHeader(request, headers, "Content-Type");
        copyHeader(request, headers, "Accept");
        copyHeader(request, headers, "Authorization");
        copyHeader(request, headers, "Idempotency-Key");
        copyHeader(request, headers, "X-Request-Id");
        copyHeader(request, headers, "X-Payment-Timestamp");
        copyHeader(request, headers, "X-Payment-Nonce");
        copyHeader(request, headers, "X-Payment-Signature");
        copyHeader(request, headers, "traceparent");
        copyHeader(request, headers, "tracestate");

        if (request.getRemoteAddr() != null && !request.getRemoteAddr().isBlank()) {
            headers.put("X-Forwarded-For", request.getRemoteAddr());
        }
        if (extraHeaders != null) {
            headers.putAll(extraHeaders);
        }
        return headers;
    }

    private Map<String, String> upstreamHeaders(HttpServletRequest request, byte[] body,
                                                Map<String, String> extraHeaders) {
        Map<String, String> headers = proxyHeaders(request, extraHeaders);
        appendSignature(headers, request.getMethod(), signingTarget(request), body);
        return headers;
    }

    private void appendSignature(Map<String, String> headers, String method, String target, byte[] body) {
        if (contextSecret == null || contextSecret.isBlank()) {
            return;
        }
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = java.util.UUID.randomUUID().toString().replace("-", "");
        String signature = HmacSigner.sign(contextSecret, method, target, timestamp, nonce, body);
        headers.put(CoreInternalClient.TS_HEADER, timestamp);
        headers.put(CoreInternalClient.NONCE_HEADER, nonce);
        headers.put(CoreInternalClient.SIG_HEADER, signature);
    }


    private static String signingTarget(HttpServletRequest request) {
        return decodePath(request.getRequestURI()) + query(request);
    }

    static String decodePath(String raw) {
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

    private long subjectOf(Jwt jwt, HttpServletResponse response, HttpServletRequest request) throws IOException {
        try {
            return Long.parseLong(jwt.getSubject());
        } catch (RuntimeException invalid) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHORIZED",
                    "未认证", "", GatewaySecurityConfig.requestId(request));
            return -1;
        }
    }

    private String sessionIdOf(byte[] body) {
        try {
            JsonNode node = json.readTree(new String(body, StandardCharsets.UTF_8));
            String id = node.path("id").asText(null);
            return id == null || id.isBlank() ? null : id;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private Map<String, String> contextHeaders(Jwt jwt) {
        if (jwt == null || contextSecret == null || contextSecret.isBlank()) {
            return Map.of();
        }
        long exp = Instant.now().plusSeconds(60).getEpochSecond();
        if (jwt.getExpiresAt() != null) {
            exp = Math.min(exp, jwt.getExpiresAt().getEpochSecond());
        }
        String payload = "{\"sub\":\"" + jwt.getSubject() + "\",\"exp\":" + exp + "}";
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String signature = HmacSigner.hmacHex(contextSecret,
                encoded.getBytes(StandardCharsets.UTF_8));
        return Map.of("X-Bookfriend-Context", encoded, "X-Bookfriend-Context-Signature", signature);
    }

    private static boolean isWebSocketUpgrade(HttpServletRequest request) {
        return "websocket".equalsIgnoreCase(request.getHeader("Upgrade"));
    }

    private static void copyHeader(HttpServletRequest request, Map<String, String> headers, String name) {
        String value = request.getHeader(name);
        if (value != null && !value.isBlank()) {
            headers.put(name, value);
        }
    }

    private static String query(HttpServletRequest request) {
        return request.getQueryString() == null ? "" : "?" + request.getQueryString();
    }

    private static String trimTrailingSlash(String url) {
        return url.replaceAll("/+$", "");
    }

    private static void writeError(HttpServletResponse response, int status, String code,
                                   String message, String detail, String requestId) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("X-Request-Id", requestId);
        response.getWriter().write(GatewayErrors.body(code, message, detail, requestId));
    }
}
