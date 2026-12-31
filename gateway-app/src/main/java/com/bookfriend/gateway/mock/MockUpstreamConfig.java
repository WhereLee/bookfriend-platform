package com.bookfriend.gateway.mock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Starts the local mock upstream when the {@code mock} profile is active. */
@Configuration
@Profile("mock")
public class MockUpstreamConfig {

    @Bean(initMethod = "start", destroyMethod = "stop")
    public MockUpstreamServer mockUpstreamServer(MockUpstreamProperties properties) {
        return new MockUpstreamServer(
                properties.getPort(),
                properties.getApiKey(),
                properties.getTtftMs(),
                properties.getChunkIntervalMs(),
                properties.isIncludeUsage());
    }
}
