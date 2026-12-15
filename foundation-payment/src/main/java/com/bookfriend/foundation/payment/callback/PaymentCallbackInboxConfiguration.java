package com.bookfriend.foundation.payment.callback;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class PaymentCallbackInboxConfiguration {

    @Bean
    public PaymentCallbackInboxHooks paymentCallbackInboxHooks() {
        return new PaymentCallbackInboxHooks() {
        };
    }
}
