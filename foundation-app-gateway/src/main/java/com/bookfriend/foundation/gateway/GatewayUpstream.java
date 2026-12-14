package com.bookfriend.foundation.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

@Component
public class GatewayUpstream {

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public HttpResponse<byte[]> send(String baseUrl, String pathAndQuery, String method,
                                     Map<String, String> headers, byte[] body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(resolveTarget(baseUrl, pathAndQuery))
                .timeout(Duration.ofSeconds(60));
        headers.forEach(builder::header);
        HttpRequest.BodyPublisher publisher = body.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body);
        builder.method(method, publisher);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }










    static URI resolveTarget(String baseUrl, String pathAndQuery) {
        URI base = parseBase(baseUrl);
        if (pathAndQuery == null || pathAndQuery.isEmpty() || pathAndQuery.charAt(0) != '/'
                || pathAndQuery.startsWith("//")) {
            throw new IllegalArgumentException("上游请求目标必须是站内绝对路径");
        }
        for (int index = 0; index < pathAndQuery.length(); index++) {
            char current = pathAndQuery.charAt(index);
            if (current <= 0x20 || current == 0x7F || current == '\\' || current == '#') {
                throw new IllegalArgumentException("上游请求目标含非法字符");
            }
        }
        int queryAt = pathAndQuery.indexOf('?');
        String rawPath = queryAt < 0 ? pathAndQuery : pathAndQuery.substring(0, queryAt);
        String rawQuery = queryAt < 0 ? null : pathAndQuery.substring(queryAt + 1);
        String targetPath = basePath(base) + removeDotSegments(rawPath);
        String text = base.getScheme() + "://" + base.getRawAuthority() + targetPath
                + (rawQuery == null ? "" : "?" + rawQuery);
        URI target;
        try {
            target = URI.create(text);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("上游请求目标非法", invalid);
        }
        if (target.getRawUserInfo() != null
                || !base.getScheme().equalsIgnoreCase(target.getScheme())
                || base.getHost() == null
                || !base.getHost().equalsIgnoreCase(target.getHost())
                || base.getPort() != target.getPort()
                || !base.getRawAuthority().equals(target.getRawAuthority())
                || !targetPath.equals(target.getRawPath())) {
            throw new IllegalArgumentException("上游请求目标越出 base origin");
        }
        return target;
    }

    private static URI parseBase(String baseUrl) {
        URI base;
        try {
            base = URI.create(baseUrl);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("上游 base URL 非法", invalid);
        }
        String scheme = base.getScheme();
        boolean http = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        if (!http || base.getHost() == null || base.getRawUserInfo() != null
                || base.getRawQuery() != null || base.getRawFragment() != null) {
            throw new IllegalArgumentException("上游 base URL 必须是 http(s) origin");
        }
        return base;
    }

    private static String basePath(URI base) {
        String path = base.getRawPath();
        if (path == null || path.isEmpty()) {
            return "";
        }
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String removeDotSegments(String rawPath) {
        String lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c")) {
            throw new IllegalArgumentException("上游请求目标不得含编码路径分隔符");
        }
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : rawPath.substring(1).split("/", -1)) {
            if (".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
                continue;
            }
            String decoded = decodeSegment(segment);
            if (".".equals(decoded) || "..".equals(decoded)) {
                throw new IllegalArgumentException("上游请求目标不得含编码 dot-segment");
            }
            for (int index = 0; index < decoded.length(); index++) {
                char current = decoded.charAt(index);
                if (current < 0x20 || current == 0x7F || current == '\\' || current == '/') {
                    throw new IllegalArgumentException("上游请求目标解码后含非法字符");
                }
            }
            segments.addLast(segment);
        }
        return "/" + String.join("/", segments);
    }

    private static String decodeSegment(String segment) {
        if (segment.indexOf('%') < 0) {
            return segment;
        }
        for (int index = 0; index < segment.length(); index++) {
            if (segment.charAt(index) == '%') {
                if (index + 2 >= segment.length()
                        || Character.digit(segment.charAt(index + 1), 16) < 0
                        || Character.digit(segment.charAt(index + 2), 16) < 0) {
                    throw new IllegalArgumentException("上游请求目标含非法百分号编码");
                }
                index += 2;
            }
        }
        return UriUtils.decode(segment, StandardCharsets.UTF_8);
    }
}
