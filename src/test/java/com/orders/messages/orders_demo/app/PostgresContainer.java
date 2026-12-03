package com.orders.messages.orders_demo.app;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import jakarta.persistence.EntityManager;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;

@SpringBootTest(properties = {
        "payments.stripe.success-url=http://localhost:3000/checkout/success",
        "payments.stripe.cancel-url=http://localhost:3000/checkout/cancel"
})
@Testcontainers
// The container restarts per test class; rebuild the datasource with its new port.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PostgresContainer {
    private static final AtomicInteger NEXT_CLIENT_ADDRESS = new AtomicInteger();
    private String testClientAddress;

    @BeforeEach
    void assignTestClientAddress() {
        testClientAddress = "2001:db8::" + Integer.toHexString(NEXT_CLIENT_ADDRESS.incrementAndGet());
    }

    protected RequestPostProcessor fromTestClient() {
        return request -> {
            request.setRemoteAddr(testClientAddress);
            return request;
        };
    }

    @Container
    @ServiceConnection
    protected static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Autowired
    protected EntityManager entityManager;

    // Business tests do not send real registration emails; verification tests capture this sender.
    @MockitoBean
    protected EmailVerificationEmailSender emailVerificationEmailSender;
}
