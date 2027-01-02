package com.bookfriend.gateway.bootstrap;

import com.bookfriend.gateway.auth.security.BearerAuthenticator;
import com.bookfriend.gateway.auth.security.BearerTokenAuthFilter;
import com.bookfriend.gateway.common.security.OpenAiSecurityErrorWriter;
import com.bookfriend.gateway.common.security.RestAccessDeniedHandler;
import com.bookfriend.gateway.common.security.RestAuthenticationEntryPoint;
import com.bookfriend.gateway.common.security.SecurityErrorWriter;
import com.bookfriend.gateway.config.GatewayProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfigurationSource;

/**
 * Two stateless filter chains:
 *
 * <ul>
 *   <li>{@code /api/**}: access JWT only, error envelope {@code {"error":{"code","message","traceId"}}}.
 *   <li>everything else ({@code /v1/**}, actuator, built-in pages): access JWT or {@code sk-bf-}
 *       service token, OpenAI-compatible error envelope on {@code /v1/**}; built-in reader/ops
 *       pages and their static assets are public shell pages that call {@code /api/**} with Bearer.
 * </ul>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    static final String CONTENT_SECURITY_POLICY = "default-src 'self'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'";

    @Bean
    @Order(1)
    public SecurityFilterChain apiFilterChain(
            HttpSecurity http,
            BearerAuthenticator authenticator,
            SecurityErrorWriter errorWriter,
            RestAuthenticationEntryPoint entryPoint,
            RestAccessDeniedHandler accessDeniedHandler,
            CorsConfigurationSource corsConfigurationSource)
            throws Exception {
        http.securityMatcher("/api/**")
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .referrerPolicy(referrer -> referrer.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .frameOptions(frame -> frame.deny()))
                .exceptionHandling(handling ->
                        handling.authenticationEntryPoint(entryPoint).accessDeniedHandler(accessDeniedHandler))
                .authorizeHttpRequests(auth -> auth.requestMatchers(
                                "/api/auth/register",
                                "/api/auth/login",
                                "/api/auth/refresh",
                                "/api/auth/logout",
                                "/api/auth/device/start",
                                "/api/auth/device/token",
                                "/api/auth/password/forgot",
                                "/api/auth/password/reset",
                                "/api/webhooks/payment/virtualpay")
                        .permitAll()
                        .requestMatchers("/api/ops/**")
                        .hasRole("OPS")
                        .anyRequest()
                        .authenticated())
                .addFilterBefore(
                        new BearerTokenAuthFilter(authenticator, errorWriter::write, false, "/api/"),
                        UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain defaultFilterChain(
            HttpSecurity http,
            BearerAuthenticator authenticator,
            OpenAiSecurityErrorWriter openAiWriter,
            GatewayProperties properties,
            CorsConfigurationSource corsConfigurationSource)
            throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .referrerPolicy(referrer -> referrer.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .frameOptions(frame -> frame.deny()))
                .exceptionHandling(handling ->
                        handling.authenticationEntryPoint(openAiWriter).accessDeniedHandler(openAiWriter))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(
                                    "/",
                                    "/reader",
                                    "/ops",
                                    "/device",
                                    "/app/**",
                                    "/actuator/health",
                                    "/actuator/health/**",
                                    "/actuator/info")
                            .permitAll();
                    // AUTH-8 / OPS-12: metrics are authenticated unless explicitly opened for a
                    // private scrape path; model/API docs are denied outright unless public-docs.
                    if (properties.getActuator().isPublicMetrics()) {
                        auth.requestMatchers("/actuator/prometheus", "/actuator/metrics/**")
                                .permitAll();
                    } else {
                        auth.requestMatchers("/actuator/prometheus", "/actuator/metrics/**")
                                .authenticated();
                    }
                    if (properties.getOpenapi().isPublicDocs()) {
                        auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html")
                                .permitAll();
                    } else {
                        auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html")
                                .denyAll();
                    }
                    auth.anyRequest().authenticated();
                })
                .addFilterBefore(
                        new BearerTokenAuthFilter(authenticator, openAiWriter::write, true, "/v1/", "/actuator/"),
                        UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
