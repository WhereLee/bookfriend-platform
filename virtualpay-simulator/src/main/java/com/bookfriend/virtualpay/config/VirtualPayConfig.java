package com.bookfriend.virtualpay.config;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Infrastructure beans for the simulator (clock + outbound HTTP client). */
@Configuration
public class VirtualPayConfig {

    @Bean
    public Clock virtualPayClock() {
        return Clock.systemUTC();
    }

    @Bean
    public HttpClient virtualPayHttpClient(VirtualPayProperties properties) {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getNotify().getConnectTimeoutMs()))
                .build();
    }
}
