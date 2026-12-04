package com.orders.messages.orders_demo.app;

import java.io.IOException;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import com.stripe.StripeClient;

/** Connects the real Stripe SDK to a local server for integration tests. */
@TestConfiguration(proxyBeanMethods = false)
public class StripeHttpTestConfiguration {
    @Bean(destroyMethod = "close")
    public StripeHttpStub stripeHttpStub() throws IOException {
        return new StripeHttpStub();
    }

    @Bean
    @Primary
    public StripeClient localStripeClient(StripeHttpStub stripeHttpStub) {
        return StripeClient.builder()
                .setApiKey("sk_test_local_http_stub")
                .setApiBase(stripeHttpStub.baseUrl())
                .setConnectTimeout(2000)
                .setReadTimeout(2000)
                .setMaxNetworkRetries(0)
                .build();
    }
}
