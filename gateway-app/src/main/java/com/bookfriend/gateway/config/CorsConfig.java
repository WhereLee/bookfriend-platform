package com.bookfriend.gateway.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Configurable CORS allowlist for independent front-end origins ({@code bf.gateway.cors.
 * allowed-origins}). Exact http/https origins only; wildcards are rejected at startup. Empty
 * list keeps the API same-origin only. Credentials are not allowed (Bearer tokens only).
 */
@Configuration
public class CorsConfig {

    @Bean
    public CorsConfigurationSource corsConfigurationSource(GatewayProperties properties) {
        List<String> origins = validateOrigins(properties.getCors().getAllowedOrigins());
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(origins);
        config.setAllowedMethods(List.of("GET", "POST", "PATCH", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Trace-Id"));
        config.setExposedHeaders(List.of("X-Trace-Id", "Content-Disposition", "Retry-After"));
        config.setAllowCredentials(false);
        config.setMaxAge(600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        source.registerCorsConfiguration("/v1/**", config);
        return source;
    }

    private static List<String> validateOrigins(List<String> rawOrigins) {
        List<String> result = new ArrayList<>();
        if (rawOrigins == null) {
            return result;
        }
        for (String raw : rawOrigins) {
            if (raw == null) {
                continue;
            }
            String value = raw.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (value.contains("*")) {
                throw new IllegalStateException("bf.gateway.cors.allowed-origins must not contain wildcards: " + value);
            }
            URI uri;
            try {
                uri = new URI(value);
            } catch (URISyntaxException e) {
                throw new IllegalStateException("invalid CORS origin: " + value, e);
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IllegalStateException("CORS origin must use http/https: " + value);
            }
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                throw new IllegalStateException("CORS origin must be scheme://host[:port]: " + value);
            }
            if (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath())) {
                throw new IllegalStateException("CORS origin must not contain a path: " + value);
            }
            String normalized = scheme + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
            if (!result.contains(normalized)) {
                result.add(normalized);
            }
        }
        return result;
    }
}
