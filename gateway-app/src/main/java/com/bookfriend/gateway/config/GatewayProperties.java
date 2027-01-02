package com.bookfriend.gateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Gateway-level configuration bound from {@code bf.gateway.*}; fails fast on invalid values. */
@Validated
@ConfigurationProperties(prefix = "bf.gateway")
public class GatewayProperties {

    @NotBlank
    private String version = "dev";

    @NotBlank
    private String env = "local";

    private String businessZone = "Asia/Shanghai";

    @Valid
    @NotNull
    private final DevSeed devSeed = new DevSeed();

    @Valid
    @NotNull
    private final Openapi openapi = new Openapi();

    @Valid
    @NotNull
    private final Log log = new Log();

    @Valid
    @NotNull
    private final Stream stream = new Stream();

    @Valid
    @NotNull
    private final Limits limits = new Limits();

    @Valid
    @NotNull
    private final Billing billing = new Billing();

    @Valid
    @NotNull
    private final Cache cache = new Cache();

    @Valid
    @NotNull
    private final Jobs jobs = new Jobs();

    @Valid
    @NotNull
    private final Cors cors = new Cors();

    @Valid
    @NotNull
    private final Ops ops = new Ops();

    @Valid
    @NotNull
    private final ReaderQuery readerQuery = new ReaderQuery();

    @Valid
    @NotNull
    private final Actuator actuator = new Actuator();

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getEnv() {
        return env;
    }

    public void setEnv(String env) {
        this.env = env;
    }

    public Openapi getOpenapi() {
        return openapi;
    }

    public Log getLog() {
        return log;
    }

    public Stream getStream() {
        return stream;
    }

    public Limits getLimits() {
        return limits;
    }

    public Billing getBilling() {
        return billing;
    }

    public Cache getCache() {
        return cache;
    }

    public Jobs getJobs() {
        return jobs;
    }

    public Cors getCors() {
        return cors;
    }

    public Ops getOps() {
        return ops;
    }

    public ReaderQuery getReaderQuery() {
        return readerQuery;
    }

    public Actuator getActuator() {
        return actuator;
    }

    public String getBusinessZone() {
        return businessZone;
    }

    public void setBusinessZone(String businessZone) {
        this.businessZone = businessZone;
    }

    public DevSeed getDevSeed() {
        return devSeed;
    }
}
