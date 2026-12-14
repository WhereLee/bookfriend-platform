package com.bookfriend.foundation.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

@SpringBootApplication(scanBasePackages = "com.bookfriend.foundation.gateway",
        exclude = DataSourceAutoConfiguration.class)
public class QuotaGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(QuotaGatewayApplication.class, args);
    }
}
