package com.bookfriend.gateway.admin;

import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.metering.mapper.PricingRuleMapper;
import com.bookfriend.gateway.metering.model.PriceSnapshot;
import com.bookfriend.gateway.metering.model.PricingRuleRow;
import com.bookfriend.gateway.metering.service.PricingService;
import com.bookfriend.gateway.support.DbCleanup;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Verifies ops pricing appends evict the cached effective price (real Caffeine TTL enabled here). */
@Tag("integration")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bf.gateway.cache.metadata-ttl-seconds=60")
@ActiveProfiles("test")
class OpsPricingCacheIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PricingService pricingService;

    @Autowired
    PricingRuleMapper pricingRuleMapper;

    @Autowired
    StringRedisTemplate redis;

    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> pricingIds = new ArrayList<>();
    private long auditStartId;

    @BeforeEach
    void baseline() {
        auditStartId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_logs", Long.class);
    }

    @AfterEach
    void cleanUp() {
        for (Long id : pricingIds) {
            jdbc.update("DELETE FROM pricing_rules WHERE id = ?", id);
        }
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
        jdbc.update("DELETE FROM audit_logs WHERE id > ?", auditStartId);
    }

    @Test
    void creatingNewPriceVersionEvictsCachedEffectivePrice() throws Exception {
        String email = uniqueEmail("price-cache-ops");
        HttpResponse<String> reg = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        long opsId = json(reg.body()).get("user").get("id").asLong();
        userIds.add(opsId);
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", opsId);
        HttpResponse<String> login = postJson(
                port, "/api/auth/login", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        String opsToken = json(login.body()).get("accessToken").asText();
        String model = "cache-price-" + UUID.randomUUID().toString().substring(0, 10);

        String baseModel = "cache-base-" + UUID.randomUUID().toString().substring(0, 10);
        HttpResponse<String> baseRule = postJson(
                port,
                "/api/ops/pricing-rules",
                opsToken,
                "{\"model\":\"" + baseModel + "\",\"inputPriceMicrosPerMillion\":1000,"
                        + "\"outputPriceMicrosPerMillion\":2000,\"effectiveFrom\":\"2026-01-01T00:00:00Z\"}");
        assertThat(baseRule.statusCode()).isEqualTo(201);
        pricingIds.add(json(baseRule.body()).get("id").asLong());

        HttpResponse<String> first = postJson(
                port,
                "/api/ops/pricing-rules",
                opsToken,
                "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":1000000,"
                        + "\"outputPriceMicrosPerMillion\":2000000,\"effectiveFrom\":\"2026-01-01T00:00:00Z\"}");
        assertThat(first.statusCode()).isEqualTo(201);
        long firstId = json(first.body()).get("id").asLong();
        pricingIds.add(firstId);

        PriceSnapshot cached = pricingService.resolveEffective(model);
        assertThat(cached.priceRuleId()).isEqualTo(firstId);
        assertThat(cached.inputUnitPrice()).isEqualTo(1_000_000L);
        assertThat(pricingService.multiplierFor(baseModel)).isEqualTo(1.0);
        assertThat(pricingService.multiplierFor(model)).isEqualTo(1000.0);

        Instant now = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MILLIS);
        HttpResponse<String> second = postJson(
                port,
                "/api/ops/pricing-rules",
                opsToken,
                "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":5000000,"
                        + "\"outputPriceMicrosPerMillion\":7000000,\"effectiveFrom\":\"" + now + "\"}");
        assertThat(second.statusCode()).isEqualTo(201);
        pricingIds.add(json(second.body()).get("id").asLong());

        // Without cache eviction the cached v1 snapshot would still be served for up to 60s.
        PriceSnapshot refreshed = pricingService.resolveEffective(model);
        assertThat(refreshed.priceRuleId()).isNotEqualTo(firstId);
        assertThat(refreshed.inputUnitPrice()).isEqualTo(5_000_000L);
        assertThat(refreshed.outputUnitPrice()).isEqualTo(7_000_000L);
        // The derived multiplier is evicted together with the price cache; the captured v1 snapshot is immutable.
        assertThat(pricingService.multiplierFor(model)).isEqualTo(5000.0);
        assertThat(cached.inputUnitPrice()).isEqualTo(1_000_000L);
    }

    @Test
    void redisVersionBumpFromAnotherInstanceRefreshesCachedPrice() throws Exception {
        String email = uniqueEmail("price-cross-ops");
        HttpResponse<String> reg = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        long opsId = json(reg.body()).get("user").get("id").asLong();
        userIds.add(opsId);
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", opsId);
        HttpResponse<String> login = postJson(
                port, "/api/auth/login", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        String opsToken = json(login.body()).get("accessToken").asText();
        String model = "cache-cross-" + UUID.randomUUID().toString().substring(0, 10);

        HttpResponse<String> first = postJson(
                port,
                "/api/ops/pricing-rules",
                opsToken,
                "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":1000000,"
                        + "\"outputPriceMicrosPerMillion\":2000000,\"effectiveFrom\":\"2026-01-01T00:00:00Z\"}");
        assertThat(first.statusCode()).isEqualTo(201);
        long firstId = json(first.body()).get("id").asLong();
        pricingIds.add(firstId);
        // Warm this instance's Caffeine entry (60s TTL) with the v1 price.
        assertThat(pricingService.resolveEffective(model).priceRuleId()).isEqualTo(firstId);

        // Simulate another gateway node appending v2 and bumping the shared Redis version only.
        PricingRuleRow v2 = new PricingRuleRow();
        v2.setModel(model);
        v2.setInputPriceMicrosPerMillion(2_000_000L);
        v2.setOutputPriceMicrosPerMillion(3_000_000L);
        v2.setEffectiveFrom(Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MILLIS));
        v2.setCreatedBy(opsId);
        v2.setCreatedAt(Instant.now());
        assertThat(pricingRuleMapper.insert(v2)).isEqualTo(1);
        pricingIds.add(v2.getId());
        redis.opsForValue().increment("bf:gw:pricing:ver");

        // OPS-7: the cache key includes the shared Redis version, so this instance refetches without a local evict.
        PriceSnapshot refreshed = pricingService.resolveEffective(model);
        assertThat(refreshed.priceRuleId()).isEqualTo(v2.getId());
        assertThat(refreshed.inputUnitPrice()).isEqualTo(2_000_000L);
        assertThat(refreshed.outputUnitPrice()).isEqualTo(3_000_000L);
    }
}
