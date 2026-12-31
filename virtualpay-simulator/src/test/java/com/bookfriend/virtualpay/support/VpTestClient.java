package com.bookfriend.virtualpay.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** HttpClient wrapper that signs merchant API requests like a real merchant SDK (RSA2). */
public final class VpTestClient {

    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final int port;
    private final String appId;
    private final String kid;
    private final PrivateKey merchantPrivateKey;

    public VpTestClient(int port, String appId, String kid, PrivateKey merchantPrivateKey) {
        this.port = port;
        this.appId = appId;
        this.kid = kid;
        this.merchantPrivateKey = merchantPrivateKey;
    }

    public Map<String, Object> signedParams(
            Map<String, Object> business, String appIdOverride, String kidOverride, long timestamp, String nonce) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("appId", appIdOverride);
        params.put("kid", kidOverride);
        params.put("timestamp", String.valueOf(timestamp));
        params.put("nonce", nonce);
        params.put("sign_type", "RSA2");
        params.putAll(business);
        String signature = com.bookfriend.virtualpay.crypto.Rsa2Signer.sign(canonical(params), merchantPrivateKey);
        params.put("sign", signature);
        return params;
    }

    public HttpResponse<String> post(String path, Map<String, Object> business) throws Exception {
        return postSigned(path, signedParams(business, appId, kid, System.currentTimeMillis(), randomNonce()));
    }

    public HttpResponse<String> postSigned(String path, Map<String, Object> params) throws Exception {
        String json = MAPPER.writeValueAsString(params);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public HttpResponse<String> getBill(String billDate) throws Exception {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("billDate", billDate);
        Map<String, Object> params = signedParams(business, appId, kid, System.currentTimeMillis(), randomNonce());
        String query = params.entrySet().stream()
                .filter(entry -> !"billDate".equals(entry.getKey()))
                .map(entry -> encode(entry.getKey()) + "=" + encode(String.valueOf(entry.getValue())))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/vp/v1/bills/" + billDate + "?" + query))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public HttpResponse<String> getPage(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public HttpResponse<String> postForm(String path, String formBody) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public static String canonical(Map<String, Object> params) {
        return new TreeMap<>(params)
                .entrySet().stream()
                        .filter(entry -> entry.getValue() != null)
                        .filter(entry -> !String.valueOf(entry.getValue()).isEmpty())
                        .filter(entry -> !"sign".equals(entry.getKey()))
                        .filter(entry -> !"sign_type".equals(entry.getKey()))
                        .map(entry -> entry.getKey() + "=" + entry.getValue())
                        .collect(Collectors.joining("&"));
    }

    public static JsonNode json(HttpResponse<String> response) throws Exception {
        return MAPPER.readTree(response.body());
    }

    public static String randomNonce() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
