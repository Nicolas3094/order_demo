package com.orders.messages.orders_demo.app;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts PostgreSQL and renews the Spring context when its connection changes. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PostgresContainer {
    @Container
    @ServiceConnection
    protected static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");
}
