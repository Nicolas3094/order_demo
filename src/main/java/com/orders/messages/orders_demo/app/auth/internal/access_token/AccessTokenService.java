package com.orders.messages.orders_demo.app.auth.internal.access_token;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidAccessTokenException;
import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerNotFoundException;

@Service
public class AccessTokenService {

    private final AccessTokenRepository accessTokenRepository;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();
    private final CustomerInternalApi customerInternalApi;

    public AccessTokenService(AccessTokenRepository accessTokenRepository, Clock clock,
            CustomerInternalApi customerInternalApi) {
        this.accessTokenRepository = accessTokenRepository;
        this.clock = clock;
        this.customerInternalApi = customerInternalApi;
    }

    public LoginResponse generateLoginToken(UserAccountEntity userAccountEntity) {
        String rawToken = generateToken();
        String hashToken = hashToken(rawToken);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofMinutes(30));

        accessTokenRepository.save(AccessTokenEntity.builder()
                .account(userAccountEntity)
                .tokenHash(hashToken)
                .expiresAt(expiresAt)
                .build());

        return new LoginResponse(
                userAccountEntity.getCustomerId(),
                userAccountEntity.getEmail(),
                userAccountEntity.getRole(),
                rawToken,
                /* tokenType= */"Bearer",
                expiresAt,
                userAccountEntity.isEmailVerified());
    }

    @Transactional(readOnly = true)
    public AuthenticatedUser authenticate(String rawToken) {
        if (Objects.isNull(rawToken) || rawToken.isBlank()) {
            throw new InvalidAccessTokenException();
        }

        String hashToken = hashToken(rawToken);
        Instant now = clock.instant();

        var accessToken = accessTokenRepository.findByTokenHash(hashToken)
                .orElseThrow(InvalidAccessTokenException::new);

        if (!now.isBefore(accessToken.getExpiresAt())) {
            throw new InvalidAccessTokenException();
        }

        CustomerResponse customer;
        try {
            customer = customerInternalApi.getCustomer(accessToken.getAccount().getCustomerId());
        } catch (CustomerNotFoundException e) {
            throw new InvalidAccessTokenException();
        }

        if (customer.status().equals(CustomerStatus.BLOCKED)) {
            throw new InvalidAccessTokenException();
        }

        return new AuthenticatedUser(
                accessToken.getAccount().getId(),
                accessToken.getAccount().getCustomerId(),
                accessToken.getAccount().getEmail(),
                accessToken.getAccount().getRole(),
                accessToken.getAccount().isEmailVerified());

    }

    /** Revokes only the supplied token; an already removed token has no effect. */
    @Transactional
    public void revokeToken(String rawToken) {
        if (Objects.isNull(rawToken) || rawToken.isBlank()) {
            throw new InvalidAccessTokenException();
        }

        String tokenHash = hashToken(rawToken);
        accessTokenRepository.deleteByTokenHash(tokenHash);
    }

    /** Revokes all tokens of the account without affecting other accounts. */
    @Transactional
    public void revokeAllTokens(UUID accountId) {
        Objects.requireNonNull(accountId, "Account ID must not be null.");
        accessTokenRepository.deleteAllByAccountId(accountId);
    }

    private String generateToken() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);

        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);
    }

    private String hashToken(String rawToken) {
        try {
            byte[] hashBytes = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

}
