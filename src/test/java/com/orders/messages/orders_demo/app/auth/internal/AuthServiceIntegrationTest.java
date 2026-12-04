package com.orders.messages.orders_demo.app.auth.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.ChangePasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;

import jakarta.persistence.EntityManager;

@SpringBootTest
class AuthServiceIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;

    @Autowired
    private AuthService authService;
    @MockitoSpyBean
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private AccessTokenRepository accessTokenRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;

    private static final String PASSWORD = "a-long-test-password";
    private static final String NAME = "Test Customer";

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    private String email;
    private RegisterRequest registerRequest;

    @BeforeEach
    void setUp() {
        email = UUID.randomUUID() + "@example.com";
        registerRequest = new RegisterRequest(email, PASSWORD, NAME);
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(status -> {
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
        });
        accountIds.clear();
        customerIds.clear();
    }

    /*
     * REGISTER
     */

    @Test
    void register_WhenRequestIsValid_ShouldPersistAccountLinkedToNewCustomer() {

        var userAccountResponse = authService.register(registerRequest);
        accountIds.add(userAccountResponse.id());

        transactionTemplate.executeWithoutResult(status -> {
            var persistedUserAccount = userAccountRepository.findById(userAccountResponse.id()).orElseThrow();
            customerIds.add(persistedUserAccount.getCustomerId());
            var persistedCustomer = customerRepository.findById(persistedUserAccount.getCustomerId()).orElseThrow();

            assertThat(persistedUserAccount.getEmail()).isEqualTo(email);
            assertThat(persistedUserAccount.getRole()).isEqualTo(UserRole.CUSTOMER);
            assertThat(persistedUserAccount.getCreatedAt()).isNotNull();
            assertThat(persistedCustomer.getEmail()).isEqualTo(email);
            assertThat(persistedCustomer.getName()).isEqualTo(NAME);
            assertThat(userAccountResponse.email()).isEqualTo(email);
            assertThat(userAccountResponse.role()).isEqualTo(UserRole.CUSTOMER);
            assertThat(userAccountRepository.existsByEmail(email)).isTrue();
            assertThat(customerRepository.existsByEmail(email)).isTrue();
        });
    }

    @Test
    void register_WhenEmailAlreadyBelongsToCustomer_ShouldRejectWithoutCreatingAccountOrChangingCustomer() {
        var existingCustomer = customerRepository.saveAndFlush(new CustomerEntity(email, "Existing Customer"));
        customerIds.add(existingCustomer.getId());

        assertThatThrownBy(() -> authService.register(registerRequest))
                .isInstanceOf(DataIntegrityViolationException.class);

        transactionTemplate.executeWithoutResult(status -> {
            assertThat(userAccountRepository.existsByEmail(email)).isFalse();
            assertThat(customerRepository.existsByEmail(email)).isTrue();
            var unchangedCustomer = customerRepository.findById(existingCustomer.getId()).orElseThrow();
            assertThat(unchangedCustomer.getEmail()).isEqualTo(email);
            assertThat(unchangedCustomer.getName()).isEqualTo("Existing Customer");
            assertThat(unchangedCustomer.getStatus()).isEqualTo(existingCustomer.getStatus());
        });
    }

    @Test
    void register_WhenAccountSaveFailsAfterFlush_ShouldRollBackAccountAndCustomer() {
        var accountSaveFailure = new IllegalStateException("Account save failed after flush.");
        var originalRepositoryAnswer = mockingDetails(userAccountRepository).getMockCreationSettings()
                .getDefaultAnswer();
        doAnswer(invocation -> {
            UserAccountEntity savedUserAccount = (UserAccountEntity) originalRepositoryAnswer.answer(invocation);
            entityManager.flush();
            accountIds.add(savedUserAccount.getId());
            customerIds.add(savedUserAccount.getCustomerId());
            throw accountSaveFailure;
        }).when(userAccountRepository).save(any(UserAccountEntity.class));

        assertThatThrownBy(() -> authService.register(registerRequest)).isSameAs(accountSaveFailure);

        transactionTemplate.executeWithoutResult(status -> {
            assertThat(userAccountRepository.existsByEmail(email)).isFalse();
            assertThat(customerRepository.existsByEmail(email)).isFalse();
        });
    }

    @Test
    void register_WhenCallerTransactionFails_ShouldRollBackAccountAndCustomer() {
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            var userAccountResponse = authService.register(registerRequest);
            entityManager.flush();
            var savedUserAccount = userAccountRepository.findById(userAccountResponse.id()).orElseThrow();
            accountIds.add(savedUserAccount.getId());
            customerIds.add(savedUserAccount.getCustomerId());
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        transactionTemplate.executeWithoutResult(status -> {
            assertThat(userAccountRepository.existsByEmail(email)).isFalse();
            assertThat(customerRepository.existsByEmail(email)).isFalse();
        });
    }

    /*
     * LOG IN
     */

    @Test
    void login_WhenCredentialsAreValid_ShouldReturnExistingUnchangedAccountWithAccessToken() {
        var loginRequest = new LoginRequest(email, PASSWORD);
        var initialUser = persistUser();

        var response = authService.login(loginRequest);

        assertThat(response.customerId()).isEqualTo(initialUser.getCustomerId());
        assertThat(response.email()).isEqualTo(email);
        assertThat(response.role()).isEqualTo(UserRole.CUSTOMER);
        assertUserAndCustomerDidNotChange(initialUser, CustomerStatus.ACTIVE);
        transactionTemplate.executeWithoutResult(status -> {
            var persistedAccessToken = accessTokenRepository.findByTokenHash(
                    calculateSha256Hash(response.accessToken())).orElseThrow();

            assertThat(persistedAccessToken.getAccount()).isEqualTo(initialUser);
            assertThat(persistedAccessToken.getExpiresAt()).isEqualTo(response.expiresAt());
        });
    }

    @Test
    void login_WhenEmailDoesNotExist_ShouldRejectWithInvalidCredentials() {
        var loginRequest = new LoginRequest(email, PASSWORD);

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        transactionTemplate.executeWithoutResult(status -> {
            assertThat(userAccountRepository.existsByEmail(email)).isFalse();
            assertThat(customerRepository.existsByEmail(email)).isFalse();
        });
    }

    @Test
    void login_WhenPasswordIsIncorrect_ShouldRejectWithoutChangingAccountOrCustomer() {
        var loginRequest = new LoginRequest(email, "wrong_password");
        var initialUser = persistUser();

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        assertUserAndCustomerDidNotChange(initialUser, CustomerStatus.ACTIVE);
    }

    @Test
    void login_WhenCustomerIsBlocked_ShouldRejectWithoutChangingAccountOrCustomer() {
        var loginRequest = new LoginRequest(email, PASSWORD);
        var initialUser = persistUser(CustomerStatus.BLOCKED);

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        assertUserAndCustomerDidNotChange(initialUser, CustomerStatus.BLOCKED);
    }

    @Test
    void login_WhenAssociatedCustomerDoesNotExist_ShouldRejectWithoutChangingAccount() {
        UUID nonExistentId = UUID.randomUUID();
        var loginRequest = new LoginRequest(email, PASSWORD);
        var account = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                .customerId(nonExistentId)
                .email(email)
                .passwordHash(passwordEncoder.encode(PASSWORD))
                .build());
        accountIds.add(account.getId());
        entityManager.clear();

        assertThatThrownBy(() -> authService.login(loginRequest))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        transactionTemplate.executeWithoutResult(status -> {
            var persistedUser = userAccountRepository.findById(account.getId()).orElseThrow();

            assertThat(customerRepository.existsById(nonExistentId)).isFalse();
            assertThat(persistedUser).usingRecursiveComparison().isEqualTo(account);
        });
    }

    /*
     * CHANGE PASSWORD
     */

    @Test
    void changePassword_WhenCredentialsAreValid_ShouldPersistNewHashAndRevokeExistingTokens() {
        var initialUser = persistUser();
        var firstLoginResponse = authService.login(new LoginRequest(email, PASSWORD));
        var secondLoginResponse = authService.login(new LoginRequest(email, PASSWORD));
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-long-test-password");

        authService.changePassword(initialUser.getId(), changePasswordRequest);

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(initialUser.getId()).orElseThrow();
            assertThat(passwordEncoder.matches(changePasswordRequest.newPassword(), persistedAccount.getPasswordHash()))
                    .isTrue();
            assertThat(passwordEncoder.matches(PASSWORD, persistedAccount.getPasswordHash())).isFalse();
            assertThat(persistedAccount.getCustomerId()).isEqualTo(initialUser.getCustomerId());
            assertThat(persistedAccount.getEmail()).isEqualTo(email);
            assertThat(persistedAccount.getRole()).isEqualTo(initialUser.getRole());
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(firstLoginResponse.accessToken())))
                    .isEmpty();
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(secondLoginResponse.accessToken())))
                    .isEmpty();
        });
    }

    @Test
    void changePassword_WhenCallerTransactionFails_ShouldRestoreOriginalPasswordAndAllTokens() {
        var initialUser = persistUser();
        var firstLoginResponse = authService.login(new LoginRequest(email, PASSWORD));
        var secondLoginResponse = authService.login(new LoginRequest(email, PASSWORD));
        var changePasswordRequest = new ChangePasswordRequest(PASSWORD, "new-long-test-password");

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(transactionStatus -> {
            authService.changePassword(initialUser.getId(), changePasswordRequest);
            var changedAccount = userAccountRepository.findById(initialUser.getId()).orElseThrow();
            assertThat(passwordEncoder.matches(changePasswordRequest.newPassword(), changedAccount.getPasswordHash()))
                    .isTrue();
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(firstLoginResponse.accessToken())))
                    .isEmpty();
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(secondLoginResponse.accessToken())))
                    .isEmpty();
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        assertUserAndCustomerDidNotChange(initialUser, CustomerStatus.ACTIVE);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(firstLoginResponse.accessToken())))
                    .isPresent();
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(secondLoginResponse.accessToken())))
                    .isPresent();
        });
    }

    private void assertUserAndCustomerDidNotChange(
            UserAccountEntity initialUser,
            CustomerStatus initialCustomerStatus) {
        transactionTemplate.executeWithoutResult(status -> {
            var persistedUser = userAccountRepository.findById(initialUser.getId()).orElseThrow();
            var persistedCustomer = customerRepository.findById(initialUser.getCustomerId()).orElseThrow();

            assertThat(persistedUser).usingRecursiveComparison().isEqualTo(initialUser);
            assertThat(persistedCustomer.getName()).isEqualTo(NAME);
            assertThat(persistedCustomer.getEmail()).isEqualTo(email);
            assertThat(persistedCustomer.getStatus()).isEqualTo(initialCustomerStatus);
        });
    }

    private UserAccountEntity persistUser() {
        return transactionTemplate.execute(action -> {

            UUID customerId = customerRepository.saveAndFlush(new CustomerEntity(email, NAME)).getId();
            customerIds.add(customerId);

            var account = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customerId)
                    .email(email)
                    .passwordHash(passwordEncoder.encode(PASSWORD))
                    .build());
            accountIds.add(account.getId());

            return account;

        });
    }

    private UserAccountEntity persistUser(CustomerStatus status) {
        return transactionTemplate.execute(action -> {

            UUID customerId = customerRepository.saveAndFlush(new CustomerEntity(email, NAME, status)).getId();
            customerIds.add(customerId);

            var account = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customerId)
                    .email(email)
                    .passwordHash(passwordEncoder.encode(PASSWORD))
                    .build());
            accountIds.add(account.getId());

            return account;

        });
    }

    private String calculateSha256Hash(String rawToken) {
        try {
            byte[] tokenBytes = rawToken.getBytes(StandardCharsets.UTF_8);
            byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256").digest(tokenBytes);
            return HexFormat.of().formatHex(tokenHashBytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }
}
