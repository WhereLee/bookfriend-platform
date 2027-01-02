package com.bookfriend.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.config.ProductionSafetyCheck;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.yaml.snakeyaml.Yaml;

/** OPS-28: profile-level configuration behaviour (prod locks down docs/metrics/seed and self-checks). */
class OpsConfigProfileTest {

    @Test
    @SuppressWarnings("unchecked")
    void prodProfileDisablesPublicDocsSpringdocAndDevSeed() throws Exception {
        Map<String, Object> root;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("application-prod.yml")) {
            assertThat(in).as("application-prod.yml on the classpath").isNotNull();
            root = (Map<String, Object>) new Yaml().load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        Map<String, Object> gateway = nested(root, "bf", "gateway");
        assertThat(nested(gateway, "openapi").get("public-docs")).isEqualTo(false);
        assertThat(nested(gateway, "actuator").get("public-metrics")).isEqualTo(false);
        assertThat(nested(gateway, "dev-seed").get("enabled")).isEqualTo(false);
        Map<String, Object> springdoc = nested(root, "springdoc");
        assertThat(nested(springdoc, "api-docs").get("enabled")).isEqualTo(false);
        assertThat(nested(springdoc, "swagger-ui").get("enabled")).isEqualTo(false);
        assertThat(nested(root, "spring", "config", "activate").get("on-profile"))
                .isEqualTo("prod");
        assertThat(nested(root, "management", "endpoints", "web", "exposure")
                        .get("include")
                        .toString())
                .isEqualTo("health,prometheus");
    }

    @Test
    void productionSafetyCheckRejectsUnsafeProdSettings() {
        GatewayProperties unsafeDocs = prodProperties();
        unsafeDocs.getOpenapi().setPublicDocs(true);
        assertThatThrownBy(() -> new ProductionSafetyCheck(unsafeDocs, safeEnv()).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("public-docs");

        GatewayProperties unsafeMetrics = prodProperties();
        unsafeMetrics.getActuator().setPublicMetrics(true);
        assertThatThrownBy(() -> new ProductionSafetyCheck(unsafeMetrics, safeEnv()).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("actuator");

        MockEnvironment seed = safeEnv().withProperty("bf.gateway.dev-seed.enabled", "true");
        assertThatThrownBy(() -> new ProductionSafetyCheck(prodProperties(), seed).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dev-seed");

        MockEnvironment noKey = new MockEnvironment().withProperty("bf.gateway.auth.jwt.secrets", "t1:c2VjcmV0");
        assertThatThrownBy(() -> new ProductionSafetyCheck(prodProperties(), noKey).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MASTER_KEY");

        MockEnvironment noJwt = new MockEnvironment().withProperty("bf.gateway.crypto.master-key", "v1:x");
        assertThatThrownBy(() -> new ProductionSafetyCheck(prodProperties(), noJwt).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRETS");
    }

    @Test
    void productionSafetyCheckPassesSafeProdAndSkipsNonProd() {
        assertThatCode(() -> new ProductionSafetyCheck(prodProperties(), safeEnv()).run(null))
                .doesNotThrowAnyException();

        GatewayProperties local = new GatewayProperties();
        local.setEnv("local");
        local.getOpenapi().setPublicDocs(true);
        local.getActuator().setPublicMetrics(true);
        assertThatCode(() -> new ProductionSafetyCheck(local, new MockEnvironment()).run(null))
                .doesNotThrowAnyException();
        // dev-seed is only blocked in prod; a local environment keeps its defaults.
        assertThat(local.getEnv()).isEqualTo("local");
    }

    private static GatewayProperties prodProperties() {
        GatewayProperties properties = new GatewayProperties();
        properties.setEnv("prod");
        properties.getOpenapi().setPublicDocs(false);
        properties.getActuator().setPublicMetrics(false);
        return properties;
    }

    private static MockEnvironment safeEnv() {
        return new MockEnvironment()
                .withProperty("bf.gateway.crypto.master-key", "v1:QUFB")
                .withProperty("bf.gateway.auth.jwt.secrets", "t1:c2VjcmV0");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nested(Map<String, Object> map, String... keys) {
        Map<String, Object> current = map;
        for (String key : keys) {
            Object next = current.get(key);
            assertThat(next).as("yaml section " + key).isNotNull();
            current = (Map<String, Object>) next;
        }
        return current;
    }
}
