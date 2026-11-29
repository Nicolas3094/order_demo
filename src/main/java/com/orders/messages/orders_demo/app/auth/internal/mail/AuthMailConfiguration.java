package com.orders.messages.orders_demo.app.auth.internal.mail;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;
import org.springframework.scheduling.annotation.EnableAsync;

@Configuration(proxyBeanMethods = false)
@EnableAsync
@PropertySource({"classpath:password-reset.properties", "classpath:email-verification.properties"})
public class AuthMailConfiguration {
}
