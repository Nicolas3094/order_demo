package com.orders.messages.orders_demo.app.auth.internal;

import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.auth.api.ChangePasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationService;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.EmailAlreadyRegisteredException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordChangeException;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;
import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerNotFoundException;

@Service
public class AuthService {

    private final UserAccountRepository userAccountRepository;
    private final CustomerInternalApi customerInternalApi;
    private final PasswordEncoder passwordEncoder;
    private final AccessTokenService accessTokenService;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final EmailVerificationService emailVerificationService;

    public AuthService(UserAccountRepository userAccountRepository,
            CustomerInternalApi customerInternalApi,
            PasswordEncoder passwordEncoder,
            AccessTokenService accessTokenService,
            PasswordResetTokenRepository passwordResetTokenRepository,
            EmailVerificationService emailVerificationService) {
        this.userAccountRepository = userAccountRepository;
        this.customerInternalApi = customerInternalApi;
        this.passwordEncoder = passwordEncoder;
        this.accessTokenService = accessTokenService;
        this.passwordResetTokenRepository = passwordResetTokenRepository;
        this.emailVerificationService = emailVerificationService;
    }

    /** Ends the session represented by the supplied access token. */
    public void logout(String rawToken) {
        accessTokenService.revokeToken(rawToken);
    }

    /** Ends every session belonging to the authenticated account. */
    public void logoutAll(UUID accountId) {
        accessTokenService.revokeAllTokens(accountId);
    }

    @Transactional
    public UserAccountResponse register(RegisterRequest registerRequest) {

        if (userAccountRepository.existsByEmail(registerRequest.email())) {
            throw new EmailAlreadyRegisteredException();
        }

        UUID customerId = customerInternalApi.createCustomer(registerRequest.name(), registerRequest.email());

        var userAccount = userAccountRepository.save(UserAccountMapper.toEntity(
                registerRequest.email(),
                passwordEncoder.encode(registerRequest.password()),
                customerId));

        emailVerificationService.sendVerification(userAccount);
        return UserAccountMapper.toResponse(userAccount);
    }

    @Transactional
    public LoginResponse login(LoginRequest loginRequest) {

        UserAccountEntity userAccountEntity = userAccountRepository.findByEmail(loginRequest.email())
                .orElseThrow(InvalidCredentialsException::new);

        validatePasswordAndEmail(loginRequest, userAccountEntity);

        validateCustomerStatus(userAccountEntity.getCustomerId());

        return accessTokenService.generateLoginToken(userAccountEntity);
    }

    /** Updates the password and revokes every session in the same transaction. */
    @Transactional
    public void changePassword(UUID accountId, ChangePasswordRequest changePasswordRequest) {
        var userAccount = userAccountRepository.findByIdForUpdate(accountId)
                .orElseThrow(InvalidCredentialsException::new);

        if (!passwordEncoder.matches(changePasswordRequest.currentPassword(), userAccount.getPasswordHash())) {
            throw new InvalidCredentialsException();
        }

        if (passwordEncoder.matches(changePasswordRequest.newPassword(), userAccount.getPasswordHash())) {
            throw new InvalidPasswordChangeException();
        }

        String newPasswordHash = passwordEncoder.encode(changePasswordRequest.newPassword());
        userAccount.changePasswordHash(newPasswordHash);
        userAccountRepository.save(userAccount);
        accessTokenService.revokeAllTokens(accountId);
        passwordResetTokenRepository.deleteAllByAccountId(accountId);
    }

    private void validatePasswordAndEmail(LoginRequest loginRequest, UserAccountEntity userAccountEntity) {
        if (!passwordEncoder.matches(loginRequest.password(), userAccountEntity.getPasswordHash())
                || !loginRequest.email().equals(userAccountEntity.getEmail())) {
            throw new InvalidCredentialsException();
        }
    }

    private void validateCustomerStatus(UUID customerId) {
        CustomerResponse persistedCustomer;
        try {
            persistedCustomer = customerInternalApi.getCustomer(customerId);
        } catch (CustomerNotFoundException e) {
            throw new InvalidCredentialsException();
        }

        if (CustomerStatus.BLOCKED.equals(persistedCustomer.status())) {
            throw new InvalidCredentialsException();
        }
    }

}
