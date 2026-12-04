package com.orders.messages.orders_demo.app.auth.internal.email_verification;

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

class EmailVerificationTokenEntityTest {
    private static final String TOKEN_HASH = "a".repeat(64);
    private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T12:30:00Z");

    @Test
    void build_WhenRequiredFieldsAreProvided_ShouldPreserveFieldsWithoutGeneratedValues() {
        var userAccount = createUserAccount();

        var verificationToken = EmailVerificationTokenEntity.builder().account(userAccount)
                .tokenHash(TOKEN_HASH).expiresAt(EXPIRES_AT).build();

        assertThat(verificationToken.getAccount()).isSameAs(userAccount);
        assertThat(verificationToken.getTokenHash()).isEqualTo(TOKEN_HASH);
        assertThat(verificationToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(verificationToken.getId()).isNull();
        assertThat(verificationToken.getCreatedAt()).isNull();
    }

    @Test
    void build_WhenIdIsProvided_ShouldPreserveId() {
        UUID tokenId = UUID.randomUUID();

        var verificationToken = createEmailVerificationTokenBuilder().id(tokenId).build();

        assertThat(verificationToken.getId()).isEqualTo(tokenId);
    }

    @Test
    void build_WhenAccountIsMissing_ShouldRejectToken() {
        var verificationTokenBuilder = EmailVerificationTokenEntity.builder().tokenHash(TOKEN_HASH)
                .expiresAt(EXPIRES_AT);

        assertThatThrownBy(verificationTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Account is required.");
    }

    @Test
    void build_WhenTokenHashIsMissing_ShouldRejectToken() {
        var verificationTokenBuilder = EmailVerificationTokenEntity.builder().account(createUserAccount())
                .expiresAt(EXPIRES_AT);

        assertThatThrownBy(verificationTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Token hash is required.");
    }

    @Test
    void build_WhenExpirationIsMissing_ShouldRejectToken() {
        var verificationTokenBuilder = EmailVerificationTokenEntity.builder().account(createUserAccount())
                .tokenHash(TOKEN_HASH);

        assertThatThrownBy(verificationTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Expiration date is required.");
    }

    @Test
    void account_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createEmailVerificationTokenBuilder().account(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void tokenHash_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createEmailVerificationTokenBuilder().tokenHash(null))
                .isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t\n" })
    void tokenHash_WhenBlank_ShouldRejectValue(String blankTokenHash) {
        assertThatThrownBy(() -> createEmailVerificationTokenBuilder().tokenHash(blankTokenHash))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Token hash cannot be blank.");
    }

    @Test
    void expiresAt_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createEmailVerificationTokenBuilder().expiresAt(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void equals_WhenComparedWithItselfWithoutId_ShouldReturnTrue() {
        var verificationToken = createEmailVerificationTokenBuilder().build();

        assertThat(verificationToken.equals(verificationToken)).isTrue();
    }

    @Test
    void equals_WhenDifferentTokensHaveNoId_ShouldReturnFalseInBothDirections() {
        var firstEmailVerificationToken = createEmailVerificationTokenBuilder().build();
        var secondEmailVerificationToken = createEmailVerificationTokenBuilder().build();

        assertThat(firstEmailVerificationToken.equals(secondEmailVerificationToken)).isFalse();
        assertThat(secondEmailVerificationToken.equals(firstEmailVerificationToken)).isFalse();
    }

    @Test
    void equals_WhenTokensHaveSameIdAndDifferentFields_ShouldReturnTrueInBothDirections() {
        UUID tokenId = UUID.randomUUID();
        var firstEmailVerificationToken = createEmailVerificationTokenBuilder().id(tokenId).build();
        var secondEmailVerificationToken = createEmailVerificationTokenBuilder().id(tokenId)
                .tokenHash("b".repeat(64)).expiresAt(EXPIRES_AT.plusSeconds(60)).build();

        assertThat(firstEmailVerificationToken.equals(secondEmailVerificationToken)).isTrue();
        assertThat(secondEmailVerificationToken.equals(firstEmailVerificationToken)).isTrue();
        assertThat(firstEmailVerificationToken.hashCode()).isEqualTo(secondEmailVerificationToken.hashCode());
    }

    @Test
    void equals_WhenTokensHaveDifferentIds_ShouldReturnFalse() {
        var firstEmailVerificationToken = createEmailVerificationTokenBuilder().id(UUID.randomUUID()).build();
        var secondEmailVerificationToken = createEmailVerificationTokenBuilder().id(UUID.randomUUID()).build();

        assertThat(firstEmailVerificationToken.equals(secondEmailVerificationToken)).isFalse();
    }

    @Test
    void equals_WhenOnlyOneTokenHasId_ShouldReturnFalseInBothDirections() {
        var persistedEmailVerificationToken = createEmailVerificationTokenBuilder().id(UUID.randomUUID()).build();
        var newEmailVerificationToken = createEmailVerificationTokenBuilder().build();

        assertThat(persistedEmailVerificationToken.equals(newEmailVerificationToken)).isFalse();
        assertThat(newEmailVerificationToken.equals(persistedEmailVerificationToken)).isFalse();
    }

    @Test
    void equals_WhenComparedWithNullOrDifferentType_ShouldReturnFalse() {
        var verificationToken = createEmailVerificationTokenBuilder().build();

        assertThat(verificationToken.equals(null)).isFalse();
        assertThat(verificationToken.equals(TOKEN_HASH)).isFalse();
    }

    @Test
    void hashCode_WhenGeneratedIdIsAssigned_ShouldRemainStableAndKeepTokenInHashSet() {
        var verificationToken = createEmailVerificationTokenBuilder().build();
        int initialHashCode = verificationToken.hashCode();
        var verificationTokens = new HashSet<EmailVerificationTokenEntity>();
        verificationTokens.add(verificationToken);

        ReflectionTestUtils.setField(verificationToken, "id", UUID.randomUUID());

        assertThat(verificationToken.hashCode()).isEqualTo(initialHashCode);
        assertThat(verificationTokens.contains(verificationToken)).isTrue();
    }

    private EmailVerificationTokenEntity.Builder createEmailVerificationTokenBuilder() {
        return EmailVerificationTokenEntity.builder().account(createUserAccount()).tokenHash(TOKEN_HASH)
                .expiresAt(EXPIRES_AT);
    }

    private UserAccountEntity createUserAccount() {
        return UserAccountEntity.builder().id(UUID.randomUUID()).customerId(UUID.randomUUID())
                .email("customer@example.com").passwordHash("encoded-password-hash").build();
    }
}
