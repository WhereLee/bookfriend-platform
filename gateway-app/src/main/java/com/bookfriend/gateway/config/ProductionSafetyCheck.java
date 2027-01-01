package com.bookfriend.gateway.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * OPS-23: refuses to boot in {@code prod} with development defaults — public API docs, anonymous
 * metrics, dev seeding or missing secrets all fail fast instead of silently shipping.
 */
@Component
public class ProductionSafetyCheck implements ApplicationRunner {

    private final GatewayProperties properties;
    private final Environment environment;

    public ProductionSafetyCheck(GatewayProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!"prod".equalsIgnoreCase(properties.getEnv())) {
            return;
        }
        if (properties.getOpenapi().isPublicDocs()) {
            throw new IllegalStateException("prod 环境禁止 openapi.public-docs=true");
        }
        if (properties.getActuator().isPublicMetrics()) {
            throw new IllegalStateException("prod 环境禁止匿名暴露 actuator 指标");
        }
        if (Boolean.parseBoolean(environment.getProperty("bf.gateway.dev-seed.enabled", "false"))) {
            throw new IllegalStateException("prod 环境禁止启用 dev-seed");
        }
        if (environment.getProperty("bf.gateway.crypto.master-key", "").isBlank()) {
            throw new IllegalStateException("prod 环境必须配置 BF_GW_MASTER_KEY");
        }
        if (environment.getProperty("bf.gateway.auth.jwt.secrets", "").isBlank()) {
            throw new IllegalStateException("prod 环境必须配置 GATEWAY_JWT_SECRETS");
        }
    }
}
