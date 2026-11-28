package com.orders.messages.orders_demo.app.auth.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

import org.springframework.stereotype.Service;

import com.orders.messages.orders_demo.app.auth.api.LoginResponse;

@Service
public class AccessTokenService {

    private final AccessTokenRepository accessTokenRepository;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    public AccessTokenService(AccessTokenRepository accessTokenRepository, Clock clock) {
        this.accessTokenRepository = accessTokenRepository;
        this.clock = clock;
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
                userAccountEntity.getId(),
                userAccountEntity.getEmail(),
                userAccountEntity.getRole(),
                rawToken,
                /* tokenType= */"Bearer",
                expiresAt);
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
