package com.orders.messages.orders_demo.app.auth.internal;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.dao.DataAccessResourceFailureException;

import com.orders.messages.orders_demo.app.auth.api.ChangePasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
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

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {
    private static final UUID CUSTOMER_ID = UUID.randomUUID();
    private static final UUID ACCOUNT_ID = UUID.randomUUID();
    private static final String EMAIL = "customer@example.com";
    private static final String NAME = "Test Customer";
    private static final String PASSWORD = "a-long-test-password";

    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private UserAccountRepository userAccountRepository;
    @Mock
    private CustomerInternalApi customerInternalApi;
    @Mock
    private AccessTokenService accessTokenService;
    @Mock
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @Mock
    private EmailVerificationService emailVerificationService;

    @InjectMocks
    private AuthService authService;

    /*
     * REGISTER
     */

    @Test
    void register_WhenRequestIsValid_ShouldCreateCustomerThenSaveLinkedCustomerAccount() {
        var registerRequest = createRegisterRequest();
        var savedUserAccount = createSavedUserAccount();
        when(customerInternalApi.createCustomer(NAME, EMAIL)).thenReturn(CUSTOMER_ID);
        when(passwordEncoder.encode(PASSWORD)).thenReturn("ENCODED-PASSWORD");
        when(userAccountRepository.save(any(UserAccountEntity.class))).thenReturn(savedUserAccount);

        var userAccountResponse = authService.register(registerRequest);

        var userAccountCaptor = ArgumentCaptor.forClass(UserAccountEntity.class);
        var registrationOrder = inOrder(customerInternalApi, userAccountRepository);
        registrationOrder.verify(customerInternalApi).createCustomer(NAME, EMAIL);
        registrationOrder.verify(userAccountRepository).save(userAccountCaptor.capture());
        assertThat(userAccountCaptor.getValue().getId()).isNull();
        assertThat(userAccountCaptor.getValue().getCustomerId()).isEqualTo(CUSTOMER_ID);
        assertThat(userAccountCaptor.getValue().getEmail()).isEqualTo(EMAIL);
        assertThat(userAccountCaptor.getValue().getRole()).isEqualTo(UserRole.CUSTOMER);
        assertThat(userAccountResponse.id()).isEqualTo(ACCOUNT_ID);
        assertThat(userAccountResponse.email()).isEqualTo(EMAIL);
        assertThat(userAccountResponse.role()).isEqualTo(UserRole.CUSTOMER);
        assertThat(userAccountResponse.emailVerified()).isFalse();
        verify(emailVerificationService).sendVerification(savedUserAccount);
    }

    @Test
    void register_WhenRequestIsValid_ShouldNeverPersistRawPassword() {
        var registerRequest = createRegisterRequest();
        when(customerInternalApi.createCustomer(NAME, EMAIL)).thenReturn(CUSTOMER_ID);
        when(passwordEncoder.encode(PASSWORD)).thenReturn("ENCODED-PASSWORD");
        when(userAccountRepository.save(any(UserAccountEntity.class))).thenReturn(createSavedUserAccount());

        authService.register(registerRequest);

        var userAccountCaptor = ArgumentCaptor.forClass(UserAccountEntity.class);
        verify(userAccountRepository).save(userAccountCaptor.capture());
        assertThat(userAccountCaptor.getValue().getPasswordHash()).isNotBlank().isNotEqualTo(PASSWORD);
        assertThat(userAccountCaptor.getValue().getPasswordHash()).isEqualTo("ENCODED-PASSWORD");
    }

    @Test
    void register_WhenEmailIsAlreadyRegistered_ShouldRejectBeforeCreatingCustomerOrSavingAccount() {
        var registerRequest = createRegisterRequest();
        when(userAccountRepository.existsByEmail(EMAIL)).thenReturn(true);

        assertThatThrownBy(() -> authService.register(registerRequest))
                .isInstanceOf(EmailAlreadyRegisteredException.class)
                .hasMessage("Email is already registered.");

        verify(userAccountRepository).existsByEmail(EMAIL);
        verifyNoInteractions(customerInternalApi);
        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
    }

    @Test
    void register_WhenCustomerCreationFails_ShouldPropagateFailureWithoutSavingAccount() {
        var registerRequest = createRegisterRequest();
        var customerCreationFailure = new IllegalStateException("Customer creation failed.");
        when(customerInternalApi.createCustomer(NAME, EMAIL)).thenThrow(customerCreationFailure);

        assertThatThrownBy(() -> authService.register(registerRequest)).isSameAs(customerCreationFailure);

        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
    }

    @Test
    void register_WhenAccountSaveFails_ShouldPropagateOriginalFailure() {
        var registerRequest = createRegisterRequest();
        var accountSaveFailure = new IllegalStateException("Account save failed.");
        when(customerInternalApi.createCustomer(NAME, EMAIL)).thenReturn(CUSTOMER_ID);
        when(passwordEncoder.encode(PASSWORD)).thenReturn("ENCODED-PASSWORD");
        when(userAccountRepository.save(any(UserAccountEntity.class))).thenThrow(accountSaveFailure);

        assertThatThrownBy(() -> authService.register(registerRequest)).isSameAs(accountSaveFailure);

        var registrationOrder = inOrder(customerInternalApi, userAccountRepository);
        registrationOrder.verify(customerInternalApi).createCustomer(NAME, EMAIL);
        registrationOrder.verify(userAccountRepository).save(any(UserAccountEntity.class));
    }

    /*
     * LOG IN
     */

    @Test
    void login_WhenAccountSuccessfullyLoggedIn_ShouldReturnResponse() {
        var userAccountEntity = createSavedUserAccount();
        var loginRequest = new LoginRequest(EMAIL, PASSWORD);
        when(userAccountRepository.findByEmail(EMAIL)).thenReturn(Optional.of(userAccountEntity));
        when(customerInternalApi.getCustomer(CUSTOMER_ID)).thenReturn(CustomerResponse.builder()
                .id(CUSTOMER_ID)
                .email(EMAIL)
                .name(NAME)
                .status(CustomerStatus.ACTIVE)
                .build());
        when(passwordEncoder.matches(PASSWORD, "encoded-password-hash")).thenReturn(true);
        var expectedLoginResponse = new LoginResponse(
                CUSTOMER_ID,
                EMAIL,
                UserRole.CUSTOMER,
                "access_token",
                "Bearer",
                Instant.parse("2030-01-01T12:30:00Z"), false);
        when(accessTokenService.generateLoginToken(userAccountEntity)).thenReturn(expectedLoginResponse);

        var loginResponse = authService.login(loginRequest);

        assertThat(loginResponse).isEqualTo(expectedLoginResponse);
        verify(accessTokenService).generateLoginToken(userAccountEntity);
    }

    @Test
    void login_WhenEmailIsNotFound_ShouldThrowInvalidCredentialsException() {
        var loginRequest = new LoginRequest(EMAIL, PASSWORD);

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        verify(userAccountRepository).findByEmail(EMAIL);
        verify(customerInternalApi, never()).getCustomer(any());
        verify(passwordEncoder, never()).matches(any(), anyString());
        verifyNoInteractions(accessTokenService);
    }

    @Test
    void login_WhenCustomerNotFound_ShouldThrowInvalidCredentialsException() {
        var userAccountEntity = createSavedUserAccount();
        var loginRequest = new LoginRequest(EMAIL, PASSWORD);
        when(userAccountRepository.findByEmail(EMAIL)).thenReturn(Optional.of(userAccountEntity));
        when(passwordEncoder.matches(PASSWORD, "encoded-password-hash")).thenReturn(true);
        when(customerInternalApi.getCustomer(CUSTOMER_ID)).thenThrow(new CustomerNotFoundException());

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        verify(userAccountRepository).findByEmail(EMAIL);
        var loginOrder = inOrder(passwordEncoder, customerInternalApi);
        loginOrder.verify(passwordEncoder).matches(PASSWORD, "encoded-password-hash");
        loginOrder.verify(customerInternalApi).getCustomer(CUSTOMER_ID);
        verifyNoInteractions(accessTokenService);
    }

    @Test
    void login_WhenCustomerIsBlocked_ShouldThrowInvalidCredentialsException() {
        var userAccountEntity = createSavedUserAccount();
        var loginRequest = new LoginRequest(EMAIL, PASSWORD);
        when(userAccountRepository.findByEmail(EMAIL)).thenReturn(Optional.of(userAccountEntity));
        when(passwordEncoder.matches(PASSWORD, "encoded-password-hash")).thenReturn(true);
        when(customerInternalApi.getCustomer(CUSTOMER_ID)).thenReturn(CustomerResponse.builder()
                .id(CUSTOMER_ID)
                .email(EMAIL)
                .name(NAME)
                .status(CustomerStatus.BLOCKED)
                .build());

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        verify(userAccountRepository).findByEmail(EMAIL);
        var loginOrder = inOrder(passwordEncoder, customerInternalApi);
        loginOrder.verify(passwordEncoder).matches(PASSWORD, "encoded-password-hash");
        loginOrder.verify(customerInternalApi).getCustomer(CUSTOMER_ID);
        verifyNoInteractions(accessTokenService);
    }

    @Test
    void login_WhenPasswordDoesNotMatch_ShouldThrowInvalidCredentialsException() {
        var userAccountEntity = createSavedUserAccount();
        var loginRequest = new LoginRequest(EMAIL, PASSWORD);
        when(userAccountRepository.findByEmail(EMAIL)).thenReturn(Optional.of(userAccountEntity));
        when(passwordEncoder.matches(PASSWORD, "encoded-password-hash")).thenReturn(false);

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        verify(userAccountRepository).findByEmail(EMAIL);
        verifyNoInteractions(customerInternalApi);
        verifyNoInteractions(accessTokenService);
    }

    @Test
    void login_WhenEmailDoesNotMatch_ShouldThrowInvalidCredentialsException() {
        var userAccountEntity = createSavedUserAccount();
        var loginRequest = new LoginRequest("customer2@example.com", PASSWORD);
        when(userAccountRepository.findByEmail("customer2@example.com")).thenReturn(Optional.of(userAccountEntity));
        when(passwordEncoder.matches(PASSWORD, "encoded-password-hash")).thenReturn(true);

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        verify(userAccountRepository).findByEmail("customer2@example.com");
        verifyNoInteractions(customerInternalApi);
        verify(passwordEncoder).matches(PASSWORD, "encoded-password-hash");
        verifyNoInteractions(accessTokenService);
    }

    @Test
    void login_WhenCustomerLookupFailsUnexpectedly_ShouldPropagateOriginalFailure() {
        var savedUserAccount = createSavedUserAccount();
        var loginRequest = new LoginRequest(EMAIL, PASSWORD);
        var customerLookupFailure = new DataAccessResourceFailureException("Customer database is unavailable.");
        when(userAccountRepository.findByEmail(EMAIL)).thenReturn(Optional.of(savedUserAccount));
        when(passwordEncoder.matches(PASSWORD, "encoded-password-hash")).thenReturn(true);
        when(customerInternalApi.getCustomer(CUSTOMER_ID)).thenThrow(customerLookupFailure);

        assertThatThrownBy(() -> authService.login(loginRequest)).isSameAs(customerLookupFailure);

        var loginOrder = inOrder(passwordEncoder, customerInternalApi);
        loginOrder.verify(passwordEncoder).matches(PASSWORD, "encoded-password-hash");
        loginOrder.verify(customerInternalApi).getCustomer(CUSTOMER_ID);
        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
        verifyNoInteractions(accessTokenService);
    }

    /*
     * LOGOUT
     */

    @Test
    void logout_WhenTokenIsProvided_ShouldRevokeItWithoutChangingAccountOrCustomer() {
        String rawToken = "current-access-token";

        authService.logout(rawToken);

        verify(accessTokenService).revokeToken(rawToken);
        verifyNoInteractions(userAccountRepository, customerInternalApi, passwordEncoder);
    }

    @Test
    void logout_WhenRevocationFails_ShouldPropagateOriginalFailure() {
        String rawToken = "current-access-token";
        var tokenDeletionFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        doThrow(tokenDeletionFailure).when(accessTokenService).revokeToken(rawToken);

        assertThatThrownBy(() -> authService.logout(rawToken)).isSameAs(tokenDeletionFailure);

        verifyNoInteractions(userAccountRepository, customerInternalApi, passwordEncoder);
    }

    @Test
    void logoutAll_WhenAccountIsProvided_ShouldRevokeItsTokensWithoutChangingAccountOrCustomer() {
        authService.logoutAll(ACCOUNT_ID);

        verify(accessTokenService).revokeAllTokens(ACCOUNT_ID);
        verifyNoInteractions(userAccountRepository, customerInternalApi, passwordEncoder);
    }

    @Test
    void logoutAll_WhenRevocationFails_ShouldPropagateOriginalFailure() {
        var tokenDeletionFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        doThrow(tokenDeletionFailure).when(accessTokenService).revokeAllTokens(ACCOUNT_ID);

        assertThatThrownBy(() -> authService.logoutAll(ACCOUNT_ID)).isSameAs(tokenDeletionFailure);

        verifyNoInteractions(userAccountRepository, customerInternalApi, passwordEncoder);
    }

    /*
     * CHANGE PASSWORD
     */

    @Test
    void changePassword_WhenCurrentPasswordMatches_ShouldSaveNewHashAndRevokeAllSessions() {
        var userAccount = createSavedUserAccount();
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-secure-password");
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.of(userAccount));
        when(passwordEncoder.matches(PASSWORD, userAccount.getPasswordHash())).thenReturn(true);
        when(passwordEncoder.encode(changePasswordRequest.newPassword())).thenReturn("new-encoded-password-hash");

        authService.changePassword(ACCOUNT_ID, changePasswordRequest);

        assertThat(userAccount.getPasswordHash()).isEqualTo("new-encoded-password-hash");
        var passwordChangeOrder = inOrder(userAccountRepository, passwordEncoder, accessTokenService);
        passwordChangeOrder.verify(userAccountRepository).findByIdForUpdate(ACCOUNT_ID);
        passwordChangeOrder.verify(passwordEncoder).matches(PASSWORD, "encoded-password-hash");
        passwordChangeOrder.verify(passwordEncoder).matches(changePasswordRequest.newPassword(),
                "encoded-password-hash");
        passwordChangeOrder.verify(passwordEncoder).encode(changePasswordRequest.newPassword());
        passwordChangeOrder.verify(userAccountRepository).save(userAccount);
        passwordChangeOrder.verify(accessTokenService).revokeAllTokens(ACCOUNT_ID);
        verify(passwordResetTokenRepository).deleteAllByAccountId(ACCOUNT_ID);
        verifyNoInteractions(customerInternalApi);
    }

    @Test
    void changePassword_WhenAccountDoesNotExist_ShouldRejectWithoutChangingAnything() {
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-secure-password");
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.changePassword(ACCOUNT_ID, changePasswordRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
        verifyNoInteractions(passwordEncoder, accessTokenService, customerInternalApi);
    }

    @Test
    void changePassword_WhenCurrentPasswordDoesNotMatch_ShouldRejectWithoutSavingOrRevokingSessions() {
        var userAccount = createSavedUserAccount();
        var changePasswordRequest = new ChangePasswordRequest("wrong-current-password", "new-secure-password");
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.of(userAccount));

        assertThatThrownBy(() -> authService.changePassword(ACCOUNT_ID, changePasswordRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        assertThat(userAccount.getPasswordHash()).isEqualTo("encoded-password-hash");
        verify(passwordEncoder, never()).encode(any());
        verify(passwordEncoder, never()).matches(changePasswordRequest.newPassword(), userAccount.getPasswordHash());
        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
        verifyNoInteractions(accessTokenService, customerInternalApi);
    }

    @Test
    void changePassword_WhenNewPasswordMatchesCurrentPassword_ShouldRejectWithoutEffects() {
        var userAccount = createSavedUserAccount();
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, PASSWORD);
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.of(userAccount));
        when(passwordEncoder.matches(PASSWORD, userAccount.getPasswordHash())).thenReturn(true);

        assertThatThrownBy(() -> authService.changePassword(ACCOUNT_ID, changePasswordRequest))
                .isInstanceOf(InvalidPasswordChangeException.class)
                .hasMessage("New password must be different from the current password.");

        assertThat(userAccount.getPasswordHash()).isEqualTo("encoded-password-hash");
        verify(passwordEncoder, never()).encode(any());
        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
        verifyNoInteractions(accessTokenService, customerInternalApi);
    }

    @Test
    void changePassword_WhenEncodingFails_ShouldKeepOriginalHashAndSessions() {
        var userAccount = createSavedUserAccount();
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-secure-password");
        var encodingFailure = new IllegalStateException("Password encoding failed.");
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.of(userAccount));
        when(passwordEncoder.matches(PASSWORD, userAccount.getPasswordHash())).thenReturn(true);
        when(passwordEncoder.encode(changePasswordRequest.newPassword())).thenThrow(encodingFailure);

        assertThatThrownBy(() -> authService.changePassword(ACCOUNT_ID, changePasswordRequest))
                .isSameAs(encodingFailure);

        assertThat(userAccount.getPasswordHash()).isEqualTo("encoded-password-hash");
        verify(userAccountRepository, never()).save(any(UserAccountEntity.class));
        verifyNoInteractions(accessTokenService, customerInternalApi);
    }

    @Test
    void changePassword_WhenSavingFails_ShouldPropagateFailureWithoutRevokingSessions() {
        var userAccount = createSavedUserAccount();
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-secure-password");
        var accountSaveFailure = new DataAccessResourceFailureException("Account could not be saved.");
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.of(userAccount));
        when(passwordEncoder.matches(PASSWORD, userAccount.getPasswordHash())).thenReturn(true);
        when(passwordEncoder.encode(changePasswordRequest.newPassword())).thenReturn("new-encoded-password-hash");
        when(userAccountRepository.save(userAccount)).thenThrow(accountSaveFailure);

        assertThatThrownBy(() -> authService.changePassword(ACCOUNT_ID, changePasswordRequest))
                .isSameAs(accountSaveFailure);

        verifyNoInteractions(accessTokenService, customerInternalApi);
    }

    @Test
    void changePassword_WhenRevocationFails_ShouldPropagateFailure() {
        var userAccount = createSavedUserAccount();
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-secure-password");
        var tokenDeletionFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        when(userAccountRepository.findByIdForUpdate(ACCOUNT_ID)).thenReturn(Optional.of(userAccount));
        when(passwordEncoder.matches(PASSWORD, userAccount.getPasswordHash())).thenReturn(true);
        when(passwordEncoder.encode(changePasswordRequest.newPassword())).thenReturn("new-encoded-password-hash");
        doThrow(tokenDeletionFailure).when(accessTokenService).revokeAllTokens(ACCOUNT_ID);

        assertThatThrownBy(() -> authService.changePassword(ACCOUNT_ID, changePasswordRequest))
                .isSameAs(tokenDeletionFailure);

        verify(userAccountRepository).save(userAccount);
        verifyNoInteractions(customerInternalApi);
    }

    private RegisterRequest createRegisterRequest() {
        return new RegisterRequest(EMAIL, PASSWORD, NAME);
    }

    private UserAccountEntity createSavedUserAccount() {
        return UserAccountEntity.builder()
                .id(ACCOUNT_ID)
                .customerId(CUSTOMER_ID)
                .email(EMAIL)
                .passwordHash("encoded-password-hash")
                .build();
    }
}
