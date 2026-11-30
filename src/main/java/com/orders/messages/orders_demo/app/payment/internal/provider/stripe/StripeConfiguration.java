package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.stripe.StripeClient;

@Configuration
@EnableConfigurationProperties(StripeProperties.class)
public class StripeConfiguration {
    @Bean
    public StripeClient stripeClient(StripeProperties stripeProperties) {
        return new StripeClient(stripeProperties.apiKey());
    }
}
