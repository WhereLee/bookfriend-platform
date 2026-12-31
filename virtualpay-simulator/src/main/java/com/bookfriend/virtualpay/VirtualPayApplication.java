package com.bookfriend.virtualpay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** VirtualPay simulator entry point: a third-party payment provider with its own database. */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class VirtualPayApplication {

    public static void main(String[] args) {
        SpringApplication.run(VirtualPayApplication.class, args);
    }
}
