package com.orders.messages.orders_demo.app.auth.internal;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccessTokenRepository extends JpaRepository<AccessTokenEntity, UUID> {
    Optional<AccessTokenEntity> findByTokenHash(String tokenHash);

    @Modifying
    @Query("delete from AccessTokenEntity accessToken where accessToken.tokenHash = :tokenHash")
    void deleteByTokenHash(@Param("tokenHash") String tokenHash);

    @Modifying
    @Query("delete from AccessTokenEntity accessToken where accessToken.account.id = :accountId")
    void deleteAllByAccountId(@Param("accountId") UUID accountId);
}
