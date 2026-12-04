package com.orders.messages.orders_demo.app.auth.internal.email_verification;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EmailVerificationTokenRepository extends JpaRepository<EmailVerificationTokenEntity, UUID> {
    Optional<EmailVerificationTokenEntity> findByTokenHash(String tokenHash);

    /** Deletes tokens whose expiration is at or before the supplied instant. */
    @Modifying
    @Query("delete from EmailVerificationTokenEntity token where token.expiresAt <= :expirationTime")
    int deleteByExpiresAtLessThanEqual(@Param("expirationTime") Instant expirationTime);

    @Modifying
    @Query("delete from EmailVerificationTokenEntity token where token.account.id = :accountId")
    void deleteAllByAccountId(@Param("accountId") UUID accountId);
}
