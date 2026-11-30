package com.orders.messages.orders_demo.app.auth.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.auth.api.ForgotPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.api.VerifyEmailRequest;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuthLifecycleIntegrationTest {
    private static final String PASSWORD = "correct-test-password";
    private static final String VERIFICATION_URL = "http://localhost:3000/verify-email";
    private static final String FORGOT_PW_URL = "http://localhost:3000/reset-password";

    @Container
    @ServiceConnection
    private static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Container
    private static final GenericContainer<?> mailpit = new GenericContainer<>(
            DockerImageName.parse("axllent/mailpit:v1.27.4")).withExposedPorts(1025, 8025);

    @DynamicPropertySource
    static void configureMailpit(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.host", mailpit::getHost);
        registry.add("spring.mail.port", () -> mailpit.getMappedPort(1025));
        registry.add("app.auth.email-verification.url", () -> VERIFICATION_URL);
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private UserAccountRepository userAccountRepository;

    private RestClient mailpitClient;

    private String email;

    @BeforeEach
    void setUp() {
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(3));
        requestFactory.setReadTimeout(Duration.ofSeconds(3));
        mailpitClient = RestClient.builder().requestFactory(requestFactory)
                .baseUrl("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025)).build();
    }

    @BeforeEach
    void initialize() {
        email = UUID.randomUUID() + "@example.com";

    }

    @Test
    void shouldRegisterReceiveVerificationEmailVerifyLoginAccessOwnCustomerAndLogoutThroughHttp() throws Exception {
        var registerRequest = new RegisterRequest(email, PASSWORD, "Test Customer");
        var loginRequest = new LoginRequest(email, PASSWORD);

        var registeredAccount = register(registerRequest);
        var verificationEmail = awaitVerificationEmail(email);
        String verificationToken = extractVerificationToken(verificationEmail, VERIFICATION_URL);
        var verifiedAccount = verifyEmail(verificationToken, registeredAccount);
        var loginResponse = login(loginRequest, true);

        assertThat(loginResponse.customerId()).isNotNull();
        assertThat(loginResponse.expiresAt()).isAfter(verifiedAccount.getCreatedAt());
        mockMvc.perform(get("/api/v1/customers/{customerId}", loginResponse.customerId()))
                .andExpect(status().isUnauthorized());
        getOwnCustomer(loginResponse)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(loginResponse.customerId().toString()))
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.name").value(registerRequest.name()));
        mockMvc.perform(post("/api/v1/auth/logout")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isNoContent());
        getOwnCustomer(loginResponse).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldResetPasswordThroughEmailAndHttpRevokeExistingSessionsAndRejectReusedResetLink() throws Exception {
        var registerRequest = new RegisterRequest(email, PASSWORD, "Test Customer");
        var loginRequest = new LoginRequest(email, PASSWORD);

        register(registerRequest);
        var previousLoginResponse = login(loginRequest, false);
        performForgotPassword(new ForgotPasswordRequest(email)).andExpect(status().isAccepted());
        var resetPasswordEmail = awaitResetPasswordEmail(email);
        String resetPasswordToken = extractVerificationToken(resetPasswordEmail, FORGOT_PW_URL);
        String newPassword = "new-secure-password";
        performResetPassword(new ResetPasswordRequest(resetPasswordToken, newPassword))
                .andExpect(status().isNoContent());
        login(new LoginRequest(email, newPassword), false);

        performLogin(new LoginRequest(email, PASSWORD)).andExpect(status().isUnauthorized());
        getOwnCustomer(previousLoginResponse).andExpect(status().isUnauthorized());

        String rejectedPassword = "another-secure-password";
        performResetPassword(new ResetPasswordRequest(resetPasswordToken, rejectedPassword))
                .andExpect(status().isBadRequest());
        login(new LoginRequest(email, newPassword), false);
        performLogin(new LoginRequest(email, rejectedPassword)).andExpect(status().isUnauthorized());
    }

    private JsonNode awaitVerificationEmail(String email) {
        String subject = "Verify your Orders Demo email";

        // SMTP delivery happens asynchronously after registration commits.
        await().alias("Verification email delivered to " + email)
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(findEmailsTo(email, subject).path("messages").size()).isEqualTo(1));

        String messageId = findEmailsTo(email, subject).path("messages").get(0).path("ID").asText();

        assertThat(messageId).isNotBlank();
        var verificationEmail = mailpitClient.get().uri("/api/v1/message/{messageId}", messageId).retrieve()
                .body(JsonNode.class);
        assertThat(verificationEmail).isNotNull();
        assertThat(verificationEmail.path("Subject").asText()).isEqualTo("Verify your Orders Demo email");
        assertThat(verificationEmail.path("To").get(0).path("Address").asText()).isEqualTo(email);
        assertThat(verificationEmail.path("From").path("Address").asText()).isEqualTo("no-reply@orders-demo.local");
        return verificationEmail;
    }

    private JsonNode awaitResetPasswordEmail(String email) {
        String subject = "Reset your Orders Demo password";

        // SMTP delivery happens asynchronously after registration commits.
        await().alias("Email delivered to " + email)
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(findEmailsTo(email, subject).path("messages").size()).isEqualTo(1));

        String messageId = findEmailsTo(email, subject).path("messages").get(0).path("ID").asText();

        assertThat(messageId).isNotBlank();
        var resetPasswordEmail = mailpitClient.get().uri("/api/v1/message/{messageId}", messageId)
                .retrieve()
                .body(JsonNode.class);
        assertThat(resetPasswordEmail).isNotNull();
        assertThat(resetPasswordEmail.path("Subject").asText()).isEqualTo("Reset your Orders Demo password");
        assertThat(resetPasswordEmail.path("To").get(0).path("Address").asText()).isEqualTo(email);
        assertThat(resetPasswordEmail.path("From").path("Address").asText()).isEqualTo("no-reply@orders-demo.local");
        return resetPasswordEmail;
    }

    private JsonNode findEmailsTo(String email, String subject) {
        String mailSearchQuery = "to:" + email + " subject:\"" + subject + "\"";
        var searchResult = mailpitClient.get()
                .uri(uriBuilder -> uriBuilder.path("/api/v1/search").queryParam("query", mailSearchQuery).build())
                .retrieve().body(JsonNode.class);
        assertThat(searchResult).isNotNull();
        return searchResult;
    }

    private String extractVerificationToken(JsonNode verificationEmail, String url) {
        String verificationLink = verificationEmail.path("Text").asText().lines()
                .filter(line -> line.startsWith(url + "?"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Verification email must contain its confirmation link."));
        String verificationToken = UriComponentsBuilder.fromUriString(verificationLink).build()
                .getQueryParams().getFirst("token");
        assertThat(verificationToken).matches("[A-Za-z0-9_-]{43}");
        return verificationToken;
    }

    private ResultActions getOwnCustomer(LoginResponse loginResponse) throws Exception {
        return mockMvc.perform(get("/api/v1/customers/{customerId}", loginResponse.customerId())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()));
    }

    private UserAccountResponse register(RegisterRequest registerRequest) throws Exception {
        var registrationResult = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.role").value("CUSTOMER"))
                .andExpect(jsonPath("$.emailVerified").value(false))
                .andReturn();

        return objectMapper.readValue(
                registrationResult.getResponse().getContentAsString(), UserAccountResponse.class);
    }

    private UserAccountEntity verifyEmail(String verificationToken, UserAccountResponse registeredAccount)
            throws Exception {
        mockMvc.perform(post("/api/v1/auth/verify-email")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new VerifyEmailRequest(verificationToken))))
                .andExpect(status().isNoContent());

        var verifiedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
        assertThat(verifiedAccount.isEmailVerified()).isTrue();

        return verifiedAccount;
    }

    private LoginResponse login(LoginRequest loginRequest, boolean isEmailVerified) throws Exception {
        var loginResult = performLogin(loginRequest)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.role").value("CUSTOMER"))
                .andExpect(jsonPath("$.emailVerified").value(isEmailVerified))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.accountId").doesNotExist())
                .andReturn();

        return objectMapper.readValue(loginResult.getResponse().getContentAsString(), LoginResponse.class);
    }

    private ResultActions performForgotPassword(ForgotPasswordRequest request) throws Exception {
        return mockMvc.perform(
                post("/api/v1/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)));

    }

    private ResultActions performResetPassword(ResetPasswordRequest request) throws Exception {
        return mockMvc.perform(
                post("/api/v1/auth/reset-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)));

    }

    private ResultActions performLogin(LoginRequest loginRequest) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON));
    }
}
