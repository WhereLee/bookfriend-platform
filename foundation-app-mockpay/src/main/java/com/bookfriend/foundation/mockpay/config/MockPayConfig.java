package com.bookfriend.foundation.mockpay.config;

import java.time.Clock;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@MapperScan(basePackages = "com.bookfriend.foundation.mockpay.persistence", annotationClass = Mapper.class)
public class MockPayConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    FlywayConfigurationCustomizer mockPayFlywayCustomizer() {
        return configuration -> {
            configuration.locations("classpath:db/mockpay-migration");
            configuration.table("flyway_schema_history_mockpay");
            configuration.baselineOnMigrate(true);
            configuration.baselineVersion("0");
        };
    }

    @Bean
    ConfigurationCustomizer mockPayMyBatisCustomizer() {
        return configuration -> configuration.setArgNameBasedConstructorAutoMapping(true);
    }

    @Bean(destroyMethod = "shutdown")
    public ThreadPoolTaskScheduler taskScheduler(
            @Value("${bookfriend.scheduling.pool-size:4}") int poolSize,
            @Value("${bookfriend.scheduling.await-termination-seconds:20}") int awaitSeconds) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(2, poolSize));
        scheduler.setThreadNamePrefix("mockpay-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(Math.max(1, awaitSeconds));
        return scheduler;
    }
}
