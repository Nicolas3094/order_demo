package com.orders.messages.orders_demo.app.auth.internal;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;

@AutoConfigureMockMvc
@SpringBootTest
public class AuthControllerIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;


    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    private static final String NAME = "user_name";
    private static final String PASSWORD = "user_password";

    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;

    private String email;

    @AfterEach
    public void afterEach() {
        transactionTemplate.executeWithoutResult((action) -> {
            accountIds.forEach(userAccountRepository::deleteById);
            customerIds.forEach(customerRepository::deleteById);
            userAccountRepository.flush();
            customerRepository.flush();
        });
        accountIds.clear();
        customerIds.clear();
    }

    @BeforeEach
    void setUp() {
        email = UUID.randomUUID() + "@email.com";
    }

    /*
     * Register
     */

    @Test
    public void shouldRegisterAccountWithRequestAndPersistAccount() throws Exception {
        RegisterRequest request = new RegisterRequest(email, PASSWORD, NAME);

        MvcResult mvcResult = performRegister(request)
                .andExpect(status().isCreated())
                .andExpect(jsonPath(".id").exists())
                .andExpect(jsonPath(".email").value(email))
                .andExpect(jsonPath(".role").value("CUSTOMER"))
                .andReturn();
        var response = objectMapper.readValue(mvcResult.getResponse().getContentAsString(), UserAccountResponse.class);
        accountIds.add(response.id());

        assertAccountCustomerPersistence(response.id());
    }

    @Test
    public void shouldRejectRegisterAccountWhenEmailIsDuplicatedAndPersistUser() throws Exception {
        RegisterRequest request = new RegisterRequest(email, PASSWORD, NAME);
        RegisterRequest secondRequest = new RegisterRequest(email, "differentPassword", "differentName");

        MvcResult mvcResult = performRegister(request)
                .andExpect(status().isCreated())
                .andExpect(jsonPath(".id").exists())
                .andExpect(jsonPath(".email").value(email))
                .andExpect(jsonPath(".role").value("CUSTOMER"))
                .andReturn();
        var response = objectMapper.readValue(mvcResult.getResponse().getContentAsString(), UserAccountResponse.class);
        accountIds.add(response.id());
        performRegister(secondRequest)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Email is already registered."))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/register"));

        assertAccountCustomerPersistence(response.id());
    }

    @ParameterizedTest
    @MethodSource("emailProvider")
    public void shouldRejectRegisterAndPersistenceWhenEmailIsNotWellForm(String badEmail, String expectedErrorMessage)
            throws Exception {
        var request = new RegisterRequest(badEmail, PASSWORD, NAME);

        performRegister(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(expectedErrorMessage))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/register"));

        assertAccountIsNotPersisted(badEmail);
    }

    @ParameterizedTest
    @MethodSource("passwordProvider")
    public void shouldRejectRegisterAndPersistenceWhenBadPasswordIsFound(
            String badPassword, String expectedErrorMessage) throws Exception {
        var request = new RegisterRequest(email, badPassword, NAME);

        performRegister(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(expectedErrorMessage))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/register"));

        assertAccountIsNotPersisted(email);
    }

    @ParameterizedTest
    @MethodSource("nameProvider")
    public void shouldRejectRegisterAndPersistenceWhenBadNameIsFound(String badName, String expectedErrorMessage)
            throws Exception {
        var request = new RegisterRequest(email, PASSWORD, badName);

        performRegister(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(expectedErrorMessage))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/register"));

        assertAccountIsNotPersisted(email);
    }

    /*
     * Login
     */

    @Test
    void shouldReturnOKWithValidCredentials() throws Exception {
        var loginRequest = new LoginRequest(email, PASSWORD);
        UUID registeredUserId = persistUser();
        UUID registeredCustomerId = transactionTemplate.execute(transactionStatus ->
                userAccountRepository.findById(registeredUserId).orElseThrow().getCustomerId());

        performLogIn(loginRequest)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerId").value(registeredCustomerId.toString()))
                .andExpect(jsonPath("$.accountId").doesNotExist())
                .andExpect(jsonPath(".role").value("CUSTOMER"))
                .andExpect(jsonPath(".email").value(email))
                .andExpect(jsonPath(".accessToken").exists())
                .andExpect(jsonPath(".tokenType").value("Bearer"))
                .andExpect(jsonPath(".expiresAt").exists());

        assertAccountCustomerPersistence(registeredUserId);
    }

    @Test
    void shouldRejectLoginOnBlockedUser() throws Exception {
        var loginRequest = new LoginRequest(email, PASSWORD);
        var userId = persistUser(CustomerStatus.BLOCKED);

        performLogIn(loginRequest)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password."))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));

        assertAccountCustomerPersistenceWithCustomerStatus(userId, CustomerStatus.BLOCKED);
    }

    @ParameterizedTest
    @MethodSource("emailProvider")
    public void shouldRejectLoginAndPersistenceWhenEmailIsNotWellForm(String badEmail, String expectedErrorMessage)
            throws Exception {
        var loginRequest = new LoginRequest(badEmail, PASSWORD);

        performLogIn(loginRequest)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(expectedErrorMessage))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));

        assertAccountIsNotPersisted(badEmail);
    }

    @Test
    public void shouldRejectLoginWhenEmailNotFoundWithUnchangedAccount() throws Exception {
        var loginRequest = new LoginRequest("other@email.com", PASSWORD);
        UUID userId = persistUser();

        performLogIn(loginRequest)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password."))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));

        assertAccountCustomerPersistence(userId);
        assertAccountIsNotPersisted("other@email.com");
    }

    @ParameterizedTest
    @MethodSource("passwordProvider")
    public void shouldRejectLoginWhenBadPasswordIsFoundWithUnchangedAccount(
            String badPassword, String expectedErrorMessage) throws Exception {
        var loginRequest = new LoginRequest(email, badPassword);
        UUID userId = persistUser();

        performLogIn(loginRequest)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(expectedErrorMessage))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));

        assertAccountCustomerPersistence(userId);
    }

    @Test
    public void shouldRejectLoginWhenPasswordUnmatchedWithUnchangedAccount() throws Exception {
        var loginRequest = new LoginRequest(email, "ANOTHER_PASSWORD");
        UUID userId = persistUser();

        performLogIn(loginRequest)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password."))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));

        assertAccountCustomerPersistence(userId);
    }

    private ResultActions performRegister(RegisterRequest request) throws Exception {
        return mvc.perform(
                post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON));
    }

    private ResultActions performLogIn(LoginRequest request) throws Exception {
        return mvc.perform(
                post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON));
    }

    private void assertAccountCustomerPersistence(UUID accountId) {
        assertAccountCustomerPersistenceWithCustomerStatus(accountId, CustomerStatus.ACTIVE);
    }

    private void assertAccountCustomerPersistenceWithCustomerStatus(UUID accountId, CustomerStatus customerStatus) {
        transactionTemplate.executeWithoutResult(status -> {
            var persistedAccount = userAccountRepository.findById(accountId).orElseThrow();
            var persistedCustomer = customerRepository.findById(persistedAccount.getCustomerId()).orElseThrow();
            customerIds.add(persistedCustomer.getId());

            assertThat(persistedAccount.getRole()).isEqualTo(UserRole.CUSTOMER);
            assertThat(persistedAccount.getEmail()).isEqualTo(email);
            assertThat(passwordEncoder.matches(PASSWORD, persistedAccount.getPasswordHash())).isTrue();
            assertThat(persistedCustomer.getName()).isEqualTo(NAME);
            assertThat(persistedCustomer.getEmail()).isEqualTo(email);
            assertThat(persistedCustomer.getStatus()).isEqualTo(customerStatus);
        });
    }

    private void assertAccountIsNotPersisted(String userEmail) {
        transactionTemplate.executeWithoutResult(status -> {
            Optional<UserAccountEntity> persisted = userAccountRepository.findByEmail(userEmail);
            if (persisted.isPresent()) {
                accountIds.add(persisted.get().getId());
                customerIds.add(persisted.get().getCustomerId());
            }

            assertThat(customerRepository.existsByEmail(userEmail)).isFalse();
            assertThat(persisted).isEmpty();
        });
    }

    private UUID persistUser(CustomerStatus status) {
        return transactionTemplate.execute(action -> {

            UUID customerId = customerRepository.saveAndFlush(new CustomerEntity(email, NAME, status)).getId();
            customerIds.add(customerId);

            var account = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customerId)
                    .email(email)
                    .passwordHash(passwordEncoder.encode(PASSWORD))
                    .build());
            accountIds.add(account.getId());

            return account.getId();
        });
    }

    private UUID persistUser() {
        return persistUser(CustomerStatus.ACTIVE);
    }

    private static Stream<Arguments> emailProvider() {
        return Stream.of(
                Arguments.of("user_email_email.com", "Must be a well-formed email address."),
                Arguments.of("a".repeat(64) + "@"
                        + "b".repeat(63) + "."
                        + "c".repeat(63) + "."
                        + "d".repeat(59) + ".com", "Email size must be between 0 and 255."),
                Arguments.of("", "User email is required."),
                Arguments.of("   ", "User email is required."),
                Arguments.of(null, "User email is required."));
    }

    private static Stream<Arguments> passwordProvider() {
        return Stream.of(
                Arguments.of("a".repeat(11), "Password must contain between 12 and 128 characters."),
                Arguments.of("a".repeat(129), "Password must contain between 12 and 128 characters."),
                Arguments.of("", "User password is required."),
                Arguments.of("   ", "User password is required."),
                Arguments.of(null, "User password is required."));
    }

    private static Stream<Arguments> nameProvider() {
        return Stream.of(
                Arguments.of("a".repeat(101), "Name must not exceed 100 characters."),
                Arguments.of("", "User name is required."),
                Arguments.of("   ", "User name is required."),
                Arguments.of(null, "User name is required."));
    }
}
