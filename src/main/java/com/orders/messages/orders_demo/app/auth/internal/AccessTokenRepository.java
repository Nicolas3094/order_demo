package com.orders.messages.orders_demo.app.auth.internal;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface AccessTokenRepository extends JpaRepository<AccessTokenEntity, UUID> {
    Optional<AccessTokenEntity> findByTokenHash(String tokenHash);
}
