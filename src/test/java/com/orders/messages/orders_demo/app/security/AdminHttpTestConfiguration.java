package com.orders.messages.orders_demo.app.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;

/** Supplies an administrator to existing HTTP business tests; security tests use real tokens. */
@TestConfiguration(proxyBeanMethods = false)
public class AdminHttpTestConfiguration {
    @Bean
    public MockMvcBuilderCustomizer administratorRequests() {
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "test-admin@example.com", UserRole.ADMIN, true);
        var adminAuthentication = new UsernamePasswordAuthenticationToken(
                authenticatedAdmin, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        return builder -> builder.defaultRequest(get("/").with(authentication(adminAuthentication)));
    }
}
