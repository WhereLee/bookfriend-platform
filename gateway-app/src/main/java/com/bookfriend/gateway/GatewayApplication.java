package com.bookfriend.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Gateway application entry point.
 *
 * <p>RocketMQ auto-configuration is excluded in M0 (no broker dependency yet); M3 wires the
 * outbox relay and consumer listeners explicitly via configuration properties.
 */
@SpringBootApplication(excludeName = "org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration")
@ConfigurationPropertiesScan
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
