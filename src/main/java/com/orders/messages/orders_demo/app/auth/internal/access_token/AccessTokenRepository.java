package com.orders.messages.orders_demo.app.auth.internal.access_token;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccessTokenRepository extends JpaRepository<AccessTokenEntity, UUID> {
    Optional<AccessTokenEntity> findByTokenHash(String tokenHash);

    /** Deletes tokens whose expiration is at or before the supplied instant. */
    @Modifying
    @Query("delete from AccessTokenEntity token where token.expiresAt <= :expirationTime")
    int deleteByExpiresAtLessThanEqual(@Param("expirationTime") Instant expirationTime);

    @Modifying
    @Query("delete from AccessTokenEntity accessToken where accessToken.tokenHash = :tokenHash")
    void deleteByTokenHash(@Param("tokenHash") String tokenHash);

    @Modifying
    @Query("delete from AccessTokenEntity accessToken where accessToken.account.id = :accountId")
    void deleteAllByAccountId(@Param("accountId") UUID accountId);
}
