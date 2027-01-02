package com.bookfriend.gateway.bootstrap;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.service.EntitlementService;
import com.bookfriend.gateway.billing.service.SubscriptionService;
import com.bookfriend.gateway.common.crypto.Keyring;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.gateway.upstream.mapper.UpstreamChannelMapper;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.bookfriend.gateway.metering.mapper.PricingRuleMapper;
import com.bookfriend.gateway.metering.model.PricingRuleRow;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Local-development seed data (profile {@code local}/{@code mock}): demo reader with an active
 * subscription plan (30-day credits), mock-upstream channel, pricing rules, plan and credit pack
 * catalog. Idempotent; never enabled in prod/test.
 */
@Configuration
@Profile({"local", "mock"})
public class DevSeedConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DevSeedConfiguration.class);
    static final String DEMO_EMAIL = "reader@bookfriend.local";
    static final String DEMO_PASSWORD = "BookFriend#2026";
    static final String OPS_EMAIL = "ops@bookfriend.local";
    static final String DEMO_PLAN_CODE = "reader-monthly";
    static final String DEMO_AGREEMENT_NO = "vpa_seed_reader";
    static final String DEMO_PACK_CODE = "pack-10";
    private static final long MOCK_INPUT_PRICE_MICROS_PER_MILLION = 2_000_000L;
    private static final long MOCK_OUTPUT_PRICE_MICROS_PER_MILLION = 8_000_000L;
    private static final List<String> MOCK_MODEL_IDS = List.of("bf-mock-1", "bf-mock-tools");
    private static final String MOCK_MODELS_JSON = "["
            + "{\"id\":\"bf-mock-1\",\"display_name\":\"BookFriend Mock 1\","
            + "\"context_window\":32768,\"max_output_tokens\":4096},"
            + "{\"id\":\"bf-mock-tools\",\"display_name\":\"BookFriend Mock Tools\","
            + "\"context_window\":32768,\"max_output_tokens\":4096}]";

    @Bean
    @ConditionalOnProperty(prefix = "bf.gateway.dev-seed", name = "enabled", havingValue = "true")
    public ApplicationRunner devSeedRunner(
            UserMapper userMapper,
            WalletMapper walletMapper,
            UpstreamChannelMapper channelMapper,
            PricingRuleMapper pricingRuleMapper,
            PlanMapper planMapper,
            CreditPackMapper creditPackMapper,
            EntitlementService entitlementService,
            SubscriptionService subscriptionService,
            SubscriptionMapper subscriptionMapper,
            PasswordEncoder passwordEncoder,
            Keyring keyring,
            Clock clock,
            GatewayProperties gatewayProperties) {
        String mockUpstreamBaseUrl = gatewayProperties.getDevSeed().getMockUpstreamBaseUrl();
        return args -> {
            Instant now = clock.instant();
            boolean seededCatalog = false;
            if (planMapper.selectByCode(DEMO_PLAN_CODE) == null) {
                PlanRow plan = new PlanRow();
                plan.setCode(DEMO_PLAN_CODE);
                plan.setName("读者月卡（本地演示）");
                plan.setPriceCents(1990L);
                plan.setPeriodDays(30);
                plan.setIncludedMicros(30_000_000L);
                plan.setMaxConcurrency(5);
                plan.setRpmLimit(60);
                plan.setTpmLimit(100000);
                plan.setAllowedModelsJson(null);
                plan.setStatus("ACTIVE");
                plan.setCreatedAt(now);
                planMapper.insert(plan);
                seededCatalog = true;
            }
            if (creditPackMapper.selectByCode(DEMO_PACK_CODE) == null) {
                CreditPackRow pack = new CreditPackRow();
                pack.setCode(DEMO_PACK_CODE);
                pack.setName("额度包 10 元（本地演示）");
                pack.setPriceCents(1000L);
                pack.setIncludedMicros(10_000_000L);
                pack.setStatus("ACTIVE");
                pack.setCreatedAt(now);
                creditPackMapper.insert(pack);
                seededCatalog = true;
            }
            boolean seededUser = false;
            UserRow user = userMapper.selectByEmail(DEMO_EMAIL);
            if (user == null) {
                user = new UserRow();
                user.setEmail(DEMO_EMAIL);
                user.setPasswordHash(passwordEncoder.encode(DEMO_PASSWORD));
                user.setRole("READER");
                user.setStatus("ACTIVE");
                user.setCreatedAt(now);
                user.setUpdatedAt(now);
                userMapper.insert(user);
                WalletRow wallet = new WalletRow();
                wallet.setUserId(user.getId());
                wallet.setSubBalanceMicros(Micros.ZERO);
                wallet.setSubHeldMicros(Micros.ZERO);
                wallet.setPackBalanceMicros(Micros.ZERO);
                wallet.setPackHeldMicros(Micros.ZERO);
                wallet.setVersion(0);
                wallet.setUpdatedAt(now);
                walletMapper.insert(wallet);
                seededUser = true;
            }
            boolean seededSubscription = false;
            if (entitlementService.findActivePlan(user.getId()) == null) {
                subscriptionService.subscribe(user.getId(), DEMO_PLAN_CODE, DEMO_AGREEMENT_NO);
                seededSubscription = true;
            } else if (subscriptionMapper.selectActiveByUserId(user.getId(), clock.instant()) != null) {
                var activeSub = subscriptionMapper.selectActiveByUserId(user.getId(), clock.instant());
                if (!activeSub.isAutoRenew()
                        || activeSub.getAutoDebitAgreementNo() == null
                        || activeSub.getAutoDebitAgreementNo().isBlank()) {
                    subscriptionMapper.bindAutoRenew(activeSub.getId(), DEMO_AGREEMENT_NO, now);
                    seededSubscription = true;
                }
            }
            boolean seededOps = false;
            if (userMapper.selectByEmail(OPS_EMAIL) == null) {
                UserRow ops = new UserRow();
                ops.setEmail(OPS_EMAIL);
                ops.setPasswordHash(passwordEncoder.encode(DEMO_PASSWORD));
                ops.setRole("OPS");
                ops.setStatus("ACTIVE");
                ops.setCreatedAt(now);
                ops.setUpdatedAt(now);
                userMapper.insert(ops);
                WalletRow opsWallet = new WalletRow();
                opsWallet.setUserId(ops.getId());
                opsWallet.setSubBalanceMicros(Micros.ZERO);
                opsWallet.setSubHeldMicros(Micros.ZERO);
                opsWallet.setPackBalanceMicros(Micros.ZERO);
                opsWallet.setPackHeldMicros(Micros.ZERO);
                opsWallet.setVersion(0);
                opsWallet.setUpdatedAt(now);
                walletMapper.insert(opsWallet);
                seededOps = true;
            }
            boolean seededChannel = false;
            if (channelMapper.selectActive().isEmpty()) {
                Keyring.EncryptedSecret secret = keyring.encrypt("mock-upstream-key");
                UpstreamChannelRow channel = new UpstreamChannelRow();
                channel.setProvider("mock");
                channel.setBaseUrl(mockUpstreamBaseUrl);
                channel.setApiKeyKid(secret.kid());
                channel.setApiKeyCiphertext(secret.ciphertext());
                channel.setApiKeyLast4("t-key");
                channel.setModelsJson(MOCK_MODELS_JSON);
                channel.setWeight(100);
                channel.setMaxConcurrency(100);
                channel.setStatus("ACTIVE");
                channel.setCreatedAt(now);
                channelMapper.insert(channel);
                seededChannel = true;
            }
            boolean seededPricing = false;
            for (String model : MOCK_MODEL_IDS) {
                if (pricingRuleMapper.selectByModel(model).isEmpty()) {
                    PricingRuleRow rule = new PricingRuleRow();
                    rule.setModel(model);
                    rule.setInputPriceMicrosPerMillion(MOCK_INPUT_PRICE_MICROS_PER_MILLION);
                    rule.setOutputPriceMicrosPerMillion(MOCK_OUTPUT_PRICE_MICROS_PER_MILLION);
                    rule.setEffectiveFrom(now.minusSeconds(60));
                    rule.setCreatedAt(now);
                    pricingRuleMapper.insert(rule);
                    seededPricing = true;
                }
            }
            if (seededCatalog || seededUser || seededSubscription || seededOps || seededChannel || seededPricing) {
                log.info(
                        "dev seed applied",
                        StructuredArguments.kv("event", "dev_seed_applied"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("seededCatalog", seededCatalog),
                        StructuredArguments.kv("seededUser", seededUser),
                        StructuredArguments.kv("seededSubscription", seededSubscription),
                        StructuredArguments.kv("seededOps", seededOps),
                        StructuredArguments.kv("seededChannel", seededChannel),
                        StructuredArguments.kv("seededPricing", seededPricing));
            }
        };
    }
}
