package com.orders.messages.orders_demo.app.auth.internal.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;

import jakarta.servlet.http.HttpServletResponse;

@Configuration
public class SecurityConfiguration {
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, AccessTokenService accessTokenService)
            throws Exception {

        http.authorizeHttpRequests(authorize -> authorize
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/stripe")
                .permitAll()

                .requestMatchers(
                        HttpMethod.POST,
                        "/api/v1/auth/register",
                        "/api/v1/auth/login",
                        "/api/v1/auth/forgot-password",
                        "/api/v1/auth/reset-password",
                        "/api/v1/auth/verify-email")
                .permitAll()

                .requestMatchers(
                        HttpMethod.GET,
                        "/api/v1/products",
                        "/api/v1/products/**")
                .authenticated()

                .requestMatchers("/api/v1/products", "/api/v1/products/**")
                .hasRole("ADMIN")

                .requestMatchers(HttpMethod.GET, "/api/v1/customers")
                .hasRole("ADMIN")

                .requestMatchers(
                        HttpMethod.PATCH,
                        "/api/v1/customers/*/activate",
                        "/api/v1/customers/*/block")
                .hasRole("ADMIN")

                .requestMatchers(HttpMethod.GET, "/api/v1/orders")
                .hasRole("ADMIN")

                .requestMatchers(
                        HttpMethod.PATCH,
                        "/api/v1/orders/*/expire",
                        "/api/v1/orders/*/refund")
                .hasRole("ADMIN")

                .requestMatchers(
                        HttpMethod.PATCH,
                        "/api/v1/orders/*/items/*/price")
                .hasRole("ADMIN")

                .requestMatchers(
                        HttpMethod.PATCH,
                        "/api/v1/orders/*/payments/*/succeeded",
                        "/api/v1/orders/*/payments/*/failed")
                .hasRole("ADMIN")

                .requestMatchers(
                        HttpMethod.POST,
                        "/api/v1/customers")
                .hasRole("ADMIN")

                .anyRequest()
                .authenticated());

        http.sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.STATELESS));

        http.csrf(csrf -> csrf.disable());

        var bearerTokenAuthenticationFilter = new BearerTokenAuthenticationFilter(accessTokenService);

        http.addFilterBefore(
                bearerTokenAuthenticationFilter,
                UsernamePasswordAuthenticationFilter.class);

        http.exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint(
                        (request, response, exception) -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)));

        return http.build();
    }
}
