package com.bookfriend.gateway.config;

import com.bookfriend.gateway.common.time.BusinessCalendar;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires beans whose configuration previously leaked through {@code @Value} (OPS-25). */
@Configuration
public class CoreBeansConfig {

    @Bean
    public BusinessCalendar businessCalendar(GatewayProperties properties) {
        return new BusinessCalendar(properties.getBusinessZone());
    }
}
