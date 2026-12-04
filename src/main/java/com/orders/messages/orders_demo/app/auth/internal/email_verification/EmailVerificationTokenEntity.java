package com.orders.messages.orders_demo.app.auth.internal.email_verification;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

@Entity
@Table(name = "email_verification_token", uniqueConstraints = {
        @UniqueConstraint(name = "uk_email_verification_token_hash", columnNames = "token_hash")
})
public class EmailVerificationTokenEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "token_hash", nullable = false, length = 64)
    private String tokenHash;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "account_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    private UserAccountEntity account;

    @CreationTimestamp
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    public static class Builder {
        private UUID id;
        private UserAccountEntity account;
        private String tokenHash;
        private Instant expiresAt;

        public EmailVerificationTokenEntity build() {
            if (account == null) {
                throw new IllegalStateException("Account is required.");
            }
            if (tokenHash == null) {
                throw new IllegalStateException("Token hash is required.");
            }
            if (expiresAt == null) {
                throw new IllegalStateException("Expiration date is required.");
            }
            return new EmailVerificationTokenEntity(this);
        }

        public Builder id(UUID id) {
            this.id = id;
            return this;
        }

        public Builder tokenHash(String tokenHash) {
            this.tokenHash = Objects.requireNonNull(tokenHash);
            if (tokenHash.isBlank()) {
                throw new IllegalArgumentException("Token hash cannot be blank.");
            }
            return this;
        }

        public Builder expiresAt(Instant expiresAt) {
            this.expiresAt = Objects.requireNonNull(expiresAt);
            return this;
        }

        public Builder account(UserAccountEntity account) {
            this.account = Objects.requireNonNull(account);
            return this;
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    private EmailVerificationTokenEntity(Builder b) {
        this.id = b.id;
        this.account = b.account;
        this.tokenHash = b.tokenHash;
        this.expiresAt = b.expiresAt;
    }

    protected EmailVerificationTokenEntity() {
    }

    public UUID getId() {
        return id;
    }

    public String getTokenHash() {
        return tokenHash;
    }

    public UserAccountEntity getAccount() {
        return account;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    @Override
    public int hashCode() {
        return EmailVerificationTokenEntity.class.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (!(obj instanceof EmailVerificationTokenEntity other))
            return false;
        if (this.id == other.id && other.id == null)
            return false;
        return Objects.equals(id, other.id);
    }

}
