package com.bookfriend.foundation.mockpay;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(ChannelProperties.class)
public class MockPayApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockPayApplication.class, args);
    }
}
