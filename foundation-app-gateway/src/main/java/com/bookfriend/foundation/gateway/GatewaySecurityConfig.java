package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.ExceptionTranslationFilter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class GatewaySecurityConfig {

    static final String DEFAULT_ALLOWED_ORIGINS = "http://localhost:5173,http://127.0.0.1:5173";


    private static final Set<String> LOCAL_ORIGIN_HOSTS = Set.of(
            "localhost", "127.0.0.1", "0.0.0.0", "::1", "0:0:0:0:0:0:0:1");


    private static final Pattern IPV4_LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    private static final String JWT_PROD_GUARD_MESSAGE =
            "生产环境必须设置 BOOKFRIEND_JWT_SECRET，禁止使用空白或开发占位值"
                    + "（dev-secret/change-me/dev-only*）";

    private final String secret;
    private final List<String> allowedOrigins;

    public GatewaySecurityConfig(Environment environment,
                                 @Value("${bookfriend.security.jwt-secret}") String secret,
                                 @Value("${bookfriend.gateway.cors.allowed-origins:" + DEFAULT_ALLOWED_ORIGINS + "}")
                                 String allowedOrigins) {
        boolean prod = environment.matchesProfiles("prod");

        if (prod && InternalSecrets.isDevPlaceholder(secret)) {
            throw new IllegalStateException(JWT_PROD_GUARD_MESSAGE);
        }
        this.secret = secret;
        this.allowedOrigins = parseOrigins(allowedOrigins);
        if (prod) {
            if (this.allowedOrigins.isEmpty()) {
                throw new IllegalStateException(
                        "生产环境必须设置 bookfriend.gateway.cors.allowed-origins（CORS 白名单不得为空）");
            }
            for (String origin : this.allowedOrigins) {
                if ("*".equals(origin)) {
                    throw new IllegalStateException(
                            "生产环境 CORS 白名单不得包含通配符: " + origin);
                }
                String host = originHost(origin);
                if (host == null) {
                    throw new IllegalStateException(
                            "生产环境 CORS 白名单含无效 origin（缺少 scheme 或 host）: " + origin);
                }
                if (isLocalOrigin(origin)) {
                    throw new IllegalStateException(
                            "生产环境 CORS 白名单不得包含本机通配地址: " + origin);
                }
            }
        }
    }









    private static boolean isLocalOrigin(String origin) {
        String host = originHost(origin);
        if (host == null) {
            return false;
        }
        if (LOCAL_ORIGIN_HOSTS.contains(host)) {
            return true;
        }
        if (host.indexOf(':') < 0 && !IPV4_LITERAL.matcher(host).matches()) {
            return false;
        }
        try {
            InetAddress address = InetAddress.getByName(host);
            return address.isLoopbackAddress() || address.isAnyLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }


    private static String originHost(String origin) {
        try {
            URI uri = new URI(origin);
            String host = uri.getHost();
            if (uri.getScheme() == null || host == null) {
                return null;
            }
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }

            if (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
            return host.isEmpty() ? null : host;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static List<String> parseOrigins(String raw) {
        List<String> origins = new ArrayList<>();
        if (raw == null) {
            return origins;
        }
        for (String part : raw.split(",")) {
            String origin = part.trim();
            if (!origin.isEmpty()) {
                origins.add(origin);
            }
        }
        return origins;
    }

    @Bean
    JwtDecoder jwtDecoder() {
        SecretKey key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        return NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    SecurityFilterChain gatewayChain(
            HttpSecurity http,
            CoreInternalClient coreInternalClient,
            StringRedisTemplate redis,
            MeterRegistry metrics,
            RedisResilience redisResilience,
            Environment environment,
            @Value("${bookfriend.gateway.rate-limit.max-requests:120}") int rateLimitMaxRequests,
            @Value("${bookfriend.gateway.rate-limit.auth-max-requests:20}") int rateLimitAuthMaxRequests,
            @Value("${bookfriend.gateway.rate-limit.window-seconds:60}") long rateLimitWindowSeconds)
            throws Exception {
        GatewayRateLimitFilter rateLimitFilter = new GatewayRateLimitFilter(redis, metrics,
                redisResilience, rateLimitMaxRequests, rateLimitAuthMaxRequests,
                rateLimitWindowSeconds);
        GatewayTokenVersionFilter tokenVersionFilter = new GatewayTokenVersionFilter(coreInternalClient,
                redis, metrics, environment, redisResilience);
        GatewayMustChangePasswordFilter mustChangePasswordFilter = new GatewayMustChangePasswordFilter();
        http.csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/register", "/api/auth/login", "/api/auth/refresh")
                        .permitAll()
                        .requestMatchers("/commerce/payments/mock/callback").permitAll()
                        .requestMatchers("/actuator/health/**", "/actuator/prometheus").permitAll()
                        .requestMatchers("/api/remote.mux").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.decoder(jwtDecoder())
                        .jwtAuthenticationConverter(converter()))
                        .authenticationEntryPoint((request, response, error) -> {
                            response.setStatus(HttpStatus.UNAUTHORIZED.value());
                            response.setContentType("application/json");
                            response.setCharacterEncoding("UTF-8");
                            response.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"未认证\","
                                    + "\"detail\":\"\",\"request_id\":\"" + requestId(request) + "\"}");
                        }));
        http.addFilterAfter(tokenVersionFilter, BearerTokenAuthenticationFilter.class)
                .addFilterAfter(mustChangePasswordFilter, ExceptionTranslationFilter.class)
                .addFilterAfter(rateLimitFilter, AuthorizationFilter.class);
        return http.build();
    }

    CorsConfiguration corsConfiguration() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.addAllowedHeader("*");
        config.addAllowedMethod("*");
        config.setAllowCredentials(true);
        return config;
    }

    private CorsConfigurationSource corsConfigurationSource() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", corsConfiguration());
        return source;
    }

    private static JwtAuthenticationConverter converter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            var roles = jwt.getClaimAsStringList("roles");
            if (roles == null) {
                return java.util.List.<GrantedAuthority>of();
            }
            return roles.stream()
                    .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                    .toList();
        });
        return converter;
    }

    static String requestId(jakarta.servlet.http.HttpServletRequest request) {
        Object cached = request.getAttribute(REQUEST_ID_ATTRIBUTE);
        if (cached instanceof String value && !value.isBlank()) {
            return value;
        }
        String header = request.getHeader("X-Request-Id");
        String requestId = header == null || header.isBlank()
                ? java.util.UUID.randomUUID().toString() : header.trim();
        request.setAttribute(REQUEST_ID_ATTRIBUTE, requestId);
        return requestId;
    }

    private static final String REQUEST_ID_ATTRIBUTE = "bookfriend.requestId";
}
