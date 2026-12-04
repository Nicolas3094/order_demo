package com.orders.messages.orders_demo.app.auth.internal.access_token;

import java.time.Instant;
import java.util.HashSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;

class AccessTokenEntityTest {
    private static final String TOKEN_HASH = "a".repeat(64);
    private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T12:30:00Z");

    @Test
    void build_WhenRequiredFieldsAreProvided_ShouldPreserveFieldsWithoutGeneratedValues() {
        var userAccount = createUserAccount();

        var accessToken = AccessTokenEntity.builder().account(userAccount)
                .tokenHash(TOKEN_HASH).expiresAt(EXPIRES_AT).build();

        assertThat(accessToken.getAccount()).isSameAs(userAccount);
        assertThat(accessToken.getTokenHash()).isEqualTo(TOKEN_HASH);
        assertThat(accessToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(accessToken.getId()).isNull();
        assertThat(accessToken.getCreatedAt()).isNull();
    }

    @Test
    void build_WhenIdIsProvided_ShouldPreserveId() {
        UUID tokenId = UUID.randomUUID();

        var accessToken = createAccessTokenBuilder().id(tokenId).build();

        assertThat(accessToken.getId()).isEqualTo(tokenId);
    }

    @Test
    void build_WhenAccountIsMissing_ShouldRejectToken() {
        var accessTokenBuilder = AccessTokenEntity.builder().tokenHash(TOKEN_HASH).expiresAt(EXPIRES_AT);

        assertThatThrownBy(accessTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Account is required.");
    }

    @Test
    void build_WhenTokenHashIsMissing_ShouldRejectToken() {
        var accessTokenBuilder = AccessTokenEntity.builder().account(createUserAccount()).expiresAt(EXPIRES_AT);

        assertThatThrownBy(accessTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Token hash is required.");
    }

    @Test
    void build_WhenExpirationIsMissing_ShouldRejectToken() {
        var accessTokenBuilder = AccessTokenEntity.builder().account(createUserAccount()).tokenHash(TOKEN_HASH);

        assertThatThrownBy(accessTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Expiration date is required.");
    }

    @Test
    void account_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createAccessTokenBuilder().account(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void tokenHash_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createAccessTokenBuilder().tokenHash(null)).isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t\n" })
    void tokenHash_WhenBlank_ShouldRejectValue(String blankTokenHash) {
        assertThatThrownBy(() -> createAccessTokenBuilder().tokenHash(blankTokenHash))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Token hash cannot be blank.");
    }

    @Test
    void expiresAt_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createAccessTokenBuilder().expiresAt(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void equals_WhenComparedWithItselfWithoutId_ShouldReturnTrue() {
        var accessToken = createAccessTokenBuilder().build();

        assertThat(accessToken.equals(accessToken)).isTrue();
    }

    @Test
    void equals_WhenDifferentTokensHaveNoId_ShouldReturnFalseInBothDirections() {
        var firstAccessToken = createAccessTokenBuilder().build();
        var secondAccessToken = createAccessTokenBuilder().build();

        assertThat(firstAccessToken.equals(secondAccessToken)).isFalse();
        assertThat(secondAccessToken.equals(firstAccessToken)).isFalse();
    }

    @Test
    void equals_WhenTokensHaveSameIdAndDifferentFields_ShouldReturnTrueInBothDirections() {
        UUID tokenId = UUID.randomUUID();
        var firstAccessToken = createAccessTokenBuilder().id(tokenId).build();
        var secondAccessToken = createAccessTokenBuilder().id(tokenId)
                .tokenHash("b".repeat(64)).expiresAt(EXPIRES_AT.plusSeconds(60)).build();

        assertThat(firstAccessToken.equals(secondAccessToken)).isTrue();
        assertThat(secondAccessToken.equals(firstAccessToken)).isTrue();
        assertThat(firstAccessToken.hashCode()).isEqualTo(secondAccessToken.hashCode());
    }

    @Test
    void equals_WhenTokensHaveDifferentIds_ShouldReturnFalse() {
        var firstAccessToken = createAccessTokenBuilder().id(UUID.randomUUID()).build();
        var secondAccessToken = createAccessTokenBuilder().id(UUID.randomUUID()).build();

        assertThat(firstAccessToken.equals(secondAccessToken)).isFalse();
    }

    @Test
    void equals_WhenOnlyOneTokenHasId_ShouldReturnFalseInBothDirections() {
        var persistedAccessToken = createAccessTokenBuilder().id(UUID.randomUUID()).build();
        var newAccessToken = createAccessTokenBuilder().build();

        assertThat(persistedAccessToken.equals(newAccessToken)).isFalse();
        assertThat(newAccessToken.equals(persistedAccessToken)).isFalse();
    }

    @Test
    void equals_WhenComparedWithNullOrDifferentType_ShouldReturnFalse() {
        var accessToken = createAccessTokenBuilder().build();

        assertThat(accessToken.equals(null)).isFalse();
        assertThat(accessToken.equals(TOKEN_HASH)).isFalse();
    }

    @Test
    void hashCode_WhenGeneratedIdIsAssigned_ShouldRemainStableAndKeepTokenInHashSet() {
        var accessToken = createAccessTokenBuilder().build();
        int initialHashCode = accessToken.hashCode();
        var accessTokens = new HashSet<AccessTokenEntity>();
        accessTokens.add(accessToken);

        ReflectionTestUtils.setField(accessToken, "id", UUID.randomUUID());

        assertThat(accessToken.hashCode()).isEqualTo(initialHashCode);
        assertThat(accessTokens.contains(accessToken)).isTrue();
    }

    private AccessTokenEntity.Builder createAccessTokenBuilder() {
        return AccessTokenEntity.builder().account(createUserAccount()).tokenHash(TOKEN_HASH).expiresAt(EXPIRES_AT);
    }

    private UserAccountEntity createUserAccount() {
        return UserAccountEntity.builder().id(UUID.randomUUID()).customerId(UUID.randomUUID())
                .email("customer@example.com").passwordHash("encoded-password-hash").build();
    }
}
