package com.orders.messages.orders_demo.app.auth.internal.password_reset;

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

class PasswordResetTokenEntityTest {
    private static final String TOKEN_HASH = "a".repeat(64);
    private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T12:30:00Z");

    @Test
    void build_WhenRequiredFieldsAreProvided_ShouldPreserveFieldsWithoutGeneratedValues() {
        var userAccount = createUserAccount();

        var resetToken = PasswordResetTokenEntity.builder().account(userAccount)
                .tokenHash(TOKEN_HASH).expiresAt(EXPIRES_AT).build();

        assertThat(resetToken.getAccount()).isSameAs(userAccount);
        assertThat(resetToken.getTokenHash()).isEqualTo(TOKEN_HASH);
        assertThat(resetToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(resetToken.getId()).isNull();
        assertThat(resetToken.getCreatedAt()).isNull();
    }

    @Test
    void build_WhenIdIsProvided_ShouldPreserveId() {
        UUID tokenId = UUID.randomUUID();

        var resetToken = createPasswordResetTokenBuilder().id(tokenId).build();

        assertThat(resetToken.getId()).isEqualTo(tokenId);
    }

    @Test
    void build_WhenAccountIsMissing_ShouldRejectToken() {
        var resetTokenBuilder = PasswordResetTokenEntity.builder().tokenHash(TOKEN_HASH).expiresAt(EXPIRES_AT);

        assertThatThrownBy(resetTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Account is required.");
    }

    @Test
    void build_WhenTokenHashIsMissing_ShouldRejectToken() {
        var resetTokenBuilder = PasswordResetTokenEntity.builder().account(createUserAccount()).expiresAt(EXPIRES_AT);

        assertThatThrownBy(resetTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Token hash is required.");
    }

    @Test
    void build_WhenExpirationIsMissing_ShouldRejectToken() {
        var resetTokenBuilder = PasswordResetTokenEntity.builder().account(createUserAccount()).tokenHash(TOKEN_HASH);

        assertThatThrownBy(resetTokenBuilder::build)
                .isInstanceOf(IllegalStateException.class).hasMessage("Expiration date is required.");
    }

    @Test
    void account_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createPasswordResetTokenBuilder().account(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void tokenHash_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createPasswordResetTokenBuilder().tokenHash(null))
                .isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t\n" })
    void tokenHash_WhenBlank_ShouldRejectValue(String blankTokenHash) {
        assertThatThrownBy(() -> createPasswordResetTokenBuilder().tokenHash(blankTokenHash))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Token hash cannot be blank.");
    }

    @Test
    void expiresAt_WhenNull_ShouldRejectValue() {
        assertThatThrownBy(() -> createPasswordResetTokenBuilder().expiresAt(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void equals_WhenComparedWithItselfWithoutId_ShouldReturnTrue() {
        var resetToken = createPasswordResetTokenBuilder().build();

        assertThat(resetToken.equals(resetToken)).isTrue();
    }

    @Test
    void equals_WhenDifferentTokensHaveNoId_ShouldReturnFalseInBothDirections() {
        var firstPasswordResetToken = createPasswordResetTokenBuilder().build();
        var secondPasswordResetToken = createPasswordResetTokenBuilder().build();

        assertThat(firstPasswordResetToken.equals(secondPasswordResetToken)).isFalse();
        assertThat(secondPasswordResetToken.equals(firstPasswordResetToken)).isFalse();
    }

    @Test
    void equals_WhenTokensHaveSameIdAndDifferentFields_ShouldReturnTrueInBothDirections() {
        UUID tokenId = UUID.randomUUID();
        var firstPasswordResetToken = createPasswordResetTokenBuilder().id(tokenId).build();
        var secondPasswordResetToken = createPasswordResetTokenBuilder().id(tokenId)
                .tokenHash("b".repeat(64)).expiresAt(EXPIRES_AT.plusSeconds(60)).build();

        assertThat(firstPasswordResetToken.equals(secondPasswordResetToken)).isTrue();
        assertThat(secondPasswordResetToken.equals(firstPasswordResetToken)).isTrue();
        assertThat(firstPasswordResetToken.hashCode()).isEqualTo(secondPasswordResetToken.hashCode());
    }

    @Test
    void equals_WhenTokensHaveDifferentIds_ShouldReturnFalse() {
        var firstPasswordResetToken = createPasswordResetTokenBuilder().id(UUID.randomUUID()).build();
        var secondPasswordResetToken = createPasswordResetTokenBuilder().id(UUID.randomUUID()).build();

        assertThat(firstPasswordResetToken.equals(secondPasswordResetToken)).isFalse();
    }

    @Test
    void equals_WhenOnlyOneTokenHasId_ShouldReturnFalseInBothDirections() {
        var persistedPasswordResetToken = createPasswordResetTokenBuilder().id(UUID.randomUUID()).build();
        var newPasswordResetToken = createPasswordResetTokenBuilder().build();

        assertThat(persistedPasswordResetToken.equals(newPasswordResetToken)).isFalse();
        assertThat(newPasswordResetToken.equals(persistedPasswordResetToken)).isFalse();
    }

    @Test
    void equals_WhenComparedWithNullOrDifferentType_ShouldReturnFalse() {
        var resetToken = createPasswordResetTokenBuilder().build();

        assertThat(resetToken.equals(null)).isFalse();
        assertThat(resetToken.equals(TOKEN_HASH)).isFalse();
    }

    @Test
    void hashCode_WhenGeneratedIdIsAssigned_ShouldRemainStableAndKeepTokenInHashSet() {
        var resetToken = createPasswordResetTokenBuilder().build();
        int initialHashCode = resetToken.hashCode();
        var resetTokens = new HashSet<PasswordResetTokenEntity>();
        resetTokens.add(resetToken);

        ReflectionTestUtils.setField(resetToken, "id", UUID.randomUUID());

        assertThat(resetToken.hashCode()).isEqualTo(initialHashCode);
        assertThat(resetTokens.contains(resetToken)).isTrue();
    }

    private PasswordResetTokenEntity.Builder createPasswordResetTokenBuilder() {
        return PasswordResetTokenEntity.builder().account(createUserAccount()).tokenHash(TOKEN_HASH)
                .expiresAt(EXPIRES_AT);
    }

    private UserAccountEntity createUserAccount() {
        return UserAccountEntity.builder().id(UUID.randomUUID()).customerId(UUID.randomUUID())
                .email("customer@example.com").passwordHash("encoded-password-hash").build();
    }
}
