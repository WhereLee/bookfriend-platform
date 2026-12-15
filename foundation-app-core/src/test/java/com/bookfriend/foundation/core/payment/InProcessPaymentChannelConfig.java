package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "bookfriend.payment.channel.mode", havingValue = "inprocess")
public class InProcessPaymentChannelConfig {

    @Bean
    public InProcessPaymentChannelClient inProcessPaymentChannelClient(
            Clock clock,
            PaymentCallbackIntakeService intake,
            ObjectProvider<PaymentCallbackInboxWorker> inboxWorkers,
            @Value("${bookfriend.payment.mock-callback.secret:}") String callbackSecret) {
        return new InProcessPaymentChannelClient(clock, intake, inboxWorkers, callbackSecret);
    }
}
