package com.bookfriend.gateway.auth.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Authentication settings bound from {@code bf.gateway.auth.*}. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway.auth")
public class AuthProperties {

    @Valid
    @NotNull
    private final Jwt jwt = new Jwt();

    @Valid
    @NotNull
    private final DeviceCode deviceCode = new DeviceCode();

    @Valid
    @NotNull
    private final ServiceToken serviceToken = new ServiceToken();

    @Valid
    @NotNull
    private final RateLimit rateLimit = new RateLimit();

    public Jwt getJwt() {
        return jwt;
    }

    public DeviceCode getDeviceCode() {
        return deviceCode;
    }

    public ServiceToken getServiceToken() {
        return serviceToken;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    /** {@code secrets} format: {@code kid:base64(>=32 bytes)} entries separated by commas; first is active. */
    public static class Jwt {
        @NotBlank
        private String secrets;

        @NotNull
        private Duration accessTtl = Duration.ofMinutes(30);

        @NotNull
        private Duration refreshTtl = Duration.ofDays(14);

        public String getSecrets() {
            return secrets;
        }

        public void setSecrets(String secrets) {
            this.secrets = secrets;
        }

        public Duration getAccessTtl() {
            return accessTtl;
        }

        public void setAccessTtl(Duration accessTtl) {
            this.accessTtl = accessTtl;
        }

        public Duration getRefreshTtl() {
            return refreshTtl;
        }

        public void setRefreshTtl(Duration refreshTtl) {
            this.refreshTtl = refreshTtl;
        }
    }

    public static class DeviceCode {
        @Min(30)
        private int ttlSeconds = 600;

        @Min(1)
        private int pollIntervalSeconds = 5;

        @NotBlank
        private String verificationUri = "http://127.0.0.1:8080/device";

        public int getTtlSeconds() {
            return ttlSeconds;
        }

        public void setTtlSeconds(int ttlSeconds) {
            this.ttlSeconds = ttlSeconds;
        }

        public int getPollIntervalSeconds() {
            return pollIntervalSeconds;
        }

        public void setPollIntervalSeconds(int pollIntervalSeconds) {
            this.pollIntervalSeconds = pollIntervalSeconds;
        }

        public String getVerificationUri() {
            return verificationUri;
        }

        public void setVerificationUri(String verificationUri) {
            this.verificationUri = verificationUri;
        }
    }

    public static class ServiceToken {
        @NotBlank
        private String prefix = "sk-bf-";

        @Min(16)
        private int randomBytes = 32;

        @Min(1)
        private long lastUsedThrottleSeconds = 60;

        @Min(1)
        private long cacheTtlSeconds = 60;

        public String getPrefix() {
            return prefix;
        }

        public void setPrefix(String prefix) {
            this.prefix = prefix;
        }

        public int getRandomBytes() {
            return randomBytes;
        }

        public void setRandomBytes(int randomBytes) {
            this.randomBytes = randomBytes;
        }

        public long getLastUsedThrottleSeconds() {
            return lastUsedThrottleSeconds;
        }

        public void setLastUsedThrottleSeconds(long lastUsedThrottleSeconds) {
            this.lastUsedThrottleSeconds = lastUsedThrottleSeconds;
        }

        public long getCacheTtlSeconds() {
            return cacheTtlSeconds;
        }

        public void setCacheTtlSeconds(long cacheTtlSeconds) {
            this.cacheTtlSeconds = cacheTtlSeconds;
        }
    }

    /** Fixed-window Redis limits for credential endpoints (per client IP / IP+email). */
    public static class RateLimit {
        @Min(1)
        private int loginPerMinute = 10;

        @Min(1)
        private int registerPerMinute = 60;

        @Min(1)
        private int deviceStartPerMinute = 30;

        @Min(1)
        private int deviceTokenPerMinute = 120;

        @Min(10)
        private int windowSeconds = 60;

        public int getLoginPerMinute() {
            return loginPerMinute;
        }

        public void setLoginPerMinute(int loginPerMinute) {
            this.loginPerMinute = loginPerMinute;
        }

        public int getRegisterPerMinute() {
            return registerPerMinute;
        }

        public void setRegisterPerMinute(int registerPerMinute) {
            this.registerPerMinute = registerPerMinute;
        }

        public int getDeviceStartPerMinute() {
            return deviceStartPerMinute;
        }

        public void setDeviceStartPerMinute(int deviceStartPerMinute) {
            this.deviceStartPerMinute = deviceStartPerMinute;
        }

        public int getDeviceTokenPerMinute() {
            return deviceTokenPerMinute;
        }

        public void setDeviceTokenPerMinute(int deviceTokenPerMinute) {
            this.deviceTokenPerMinute = deviceTokenPerMinute;
        }

        public int getWindowSeconds() {
            return windowSeconds;
        }

        public void setWindowSeconds(int windowSeconds) {
            this.windowSeconds = windowSeconds;
        }
    }
}
