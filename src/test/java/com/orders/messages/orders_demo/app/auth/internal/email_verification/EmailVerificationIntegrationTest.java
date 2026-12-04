package com.orders.messages.orders_demo.app.auth.internal.email_verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.api.VerifyEmailRequest;
import com.orders.messages.orders_demo.app.auth.internal.AuthService;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidEmailVerificationTokenException;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationRequested;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.api.CreateOrderRequest;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "payments.stripe.success-url=http://localhost:3000/checkout/success",
        "payments.stripe.cancel-url=http://localhost:3000/checkout/cancel"
})
class EmailVerificationIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;
    private static final AtomicInteger NEXT_CLIENT_ADDRESS = new AtomicInteger();
    private final String testClientAddress = "2001:db8::"
            + Integer.toHexString(NEXT_CLIENT_ADDRESS.incrementAndGet());

    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String PASSWORD = "current-test-password";
    private static final String VERIFY_PATH = "/api/v1/auth/verify-email";
    private static final String RESEND_PATH = "/api/v1/auth/resend-verification";
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AuthService authService;
    @Autowired
    private EmailVerificationService emailVerificationService;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @MockitoSpyBean
    private EmailVerificationTokenRepository emailVerificationTokenRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @MockitoBean
    private Clock clock;
    @MockitoBean
    private StripeCheckoutService stripeCheckoutService;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> productIds = new ArrayList<>();
    private BlockingQueue<EmailVerificationRequested> deliveredEmails;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
        deliveredEmails = new LinkedBlockingQueue<>();
        doAnswer(invocation -> {
            deliveredEmails.add(new EmailVerificationRequested(
                    invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
            return null;
        }).when(emailVerificationEmailSender).sendEmailVerification(anyString(), anyString(), any(Instant.class));
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            orderIds.forEach(
                    orderId -> paymentAttemptRepository.deleteAll(paymentAttemptRepository.findByOrderId(orderId)));
            paymentAttemptRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            productIds.forEach(productRepository::deleteById);
            productRepository.flush();
        });
    }

    /*
     * Registration and confirmation
     */

    @Test
    void shouldRegisterUnverifiedAccountAndSendOnlyHashedTwentyFourHourToken() throws Exception {
        String accountEmail = UUID.randomUUID() + "@example.com";
        var registerJson = objectMapper.createObjectNode().put("email", accountEmail)
                .put("password", PASSWORD).put("name", "Test Customer").put("emailVerified", true);

        var registrationResult = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(registerJson)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.emailVerified").value(false)).andReturn();

        var accountResponse = objectMapper.readValue(registrationResult.getResponse().getContentAsString(),
                UserAccountResponse.class);
        var account = trackAccount(accountResponse.id());
        var verificationEmail = awaitEmail();
        var storedToken = readVerificationToken(verificationEmail.rawToken());
        assertThat(account.isEmailVerified()).isFalse();
        assertThat(verificationEmail.email()).isEqualTo(accountEmail);
        assertThat(verificationEmail.rawToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(storedToken.getTokenHash()).isNotEqualTo(verificationEmail.rawToken());
        assertThat(storedToken.getExpiresAt()).isEqualTo(FIXED_TIME.plus(Duration.ofHours(24)));
    }

    @Test
    void shouldAllowUnverifiedLoginAndProductQueriesButRejectOrderCreationWithoutEffects() throws Exception {
        var account = registerAccount();
        awaitEmail();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var createOrderRequest = CreateOrderRequest.builder().customerId(account.getCustomerId()).currency(Currency.MXN)
                .build();
        assertThat(loginResponse.emailVerified()).isFalse();

        mockMvc.perform(
                get("/api/v1/products").header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isForbidden())
                .andExpect(
                        jsonPath("$.message").value("Verify your email before creating orders or starting payments."));

        assertThat(orderRepository.findAll()).isEmpty();
        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isFalse();
    }

    @Test
    void shouldVerifyEmailWithoutLoginAndAllowOrderCreationWithExistingAccessToken() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));

        performVerification(verificationEmail.rawToken()).andExpect(status().isNoContent())
                .andExpect(content().string(""));

        var createOrderRequest = CreateOrderRequest.builder().customerId(account.getCustomerId()).currency(Currency.MXN)
                .build();
        var creationResult = mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isCreated()).andReturn();
        var createdOrder = objectMapper.readValue(creationResult.getResponse().getContentAsString(),
                OrderResponse.class);
        orderIds.add(createdOrder.id());
        var confirmedAccount = userAccountRepository.findById(account.getId()).orElseThrow();
        assertThat(confirmedAccount.isEmailVerified()).isTrue();
        assertThat(confirmedAccount.getPasswordHash()).isEqualTo(account.getPasswordHash());
        assertThat(authService.login(new LoginRequest(account.getEmail(), PASSWORD)).emailVerified()).isTrue();
        assertVerificationTokenDeleted(verificationEmail.rawToken());
    }

    private ResultActions performPaymentAttempt(UUID orderId, String accessToken,
            CreatePaymentAttemptRequest createPaymentAttemptRequest) throws Exception {
        return mockMvc.perform(
                post("/api/v1/orders/{orderId}/payments", orderId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPaymentAttemptRequest)));
    }

    @Test
    void shouldRejectPaymentForUnverifiedAccountThenAllowItAfterConfirmationWithoutNewLogin() throws Exception {
        when(clock.instant()).thenReturn(Instant.now());
        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse(
                        "cs_test_verification",
                        "https://checkout.stripe.test/payment"));

        var account = registerAccount();
        var verificationEmail = awaitEmail();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        UUID orderId = persistOrderWithProduct(account.getCustomerId());
        UUID productId = productIds.getFirst();
        var createPaymentRequest = new CreatePaymentAttemptRequest(
                PaymentProvider.STRIPE, UUID.randomUUID().toString());
        performPaymentAttempt(orderId, loginResponse.accessToken(), createPaymentRequest)
                .andExpect(status().isForbidden());
        assertThat(paymentAttemptRepository.findByOrderId(orderId)).isEmpty();
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(5L);
        performVerification(verificationEmail.rawToken()).andExpect(status().isNoContent());
        performPaymentAttempt(orderId, loginResponse.accessToken(), createPaymentRequest)
                .andExpect(status().isCreated());

        assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(3L);
    }

    @Test
    void shouldRejectConsumedLinkWithoutChangingVerifiedAccount() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        performVerification(verificationEmail.rawToken()).andExpect(status().isNoContent());

        performVerification(verificationEmail.rawToken()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid or expired email verification token."));

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(longs = { 0, 1 })
    void shouldRejectExpiredLinkAtOrAfterDeadlineWithoutVerifyingAccount(long secondsAfterDeadline) throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        when(clock.instant()).thenReturn(verificationEmail.expiresAt().plusSeconds(secondsAfterDeadline));

        performVerification(verificationEmail.rawToken()).andExpect(status().isBadRequest());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isFalse();
        assertThat(readVerificationToken(verificationEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldAcceptLinkOneNanosecondBeforeDeadline() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        when(clock.instant()).thenReturn(verificationEmail.expiresAt().minusNanos(1));

        performVerification(verificationEmail.rawToken()).andExpect(status().isNoContent());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "unknown-token" })
    void shouldRejectInvalidVerificationToken(String invalidToken) throws Exception {
        performVerification(invalidToken).andExpect(status().isBadRequest());
    }

    /*
     * Resend verification
     */

    @Test
    void shouldResendOnlyToAuthenticatedAccountAndConsumeAllItsLinksOnConfirmation() throws Exception {
        var account = registerAccount();
        var initialEmail = awaitEmail();
        var otherAccount = registerAccount();
        var otherEmail = awaitEmail();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        String resendJson = "{\"accountId\":\"" + otherAccount.getId() + "\",\"email\":\"attacker@example.com\"}";

        mockMvc.perform(post(RESEND_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON).content(resendJson)).andExpect(status().isAccepted());
        var resentEmail = awaitEmail();

        assertThat(resentEmail.email()).isEqualTo(account.getEmail());
        assertThat(resentEmail.rawToken()).isNotEqualTo(initialEmail.rawToken());
        performVerification(resentEmail.rawToken()).andExpect(status().isNoContent());
        assertVerificationTokenDeleted(initialEmail.rawToken());
        assertVerificationTokenDeleted(resentEmail.rawToken());
        assertThat(userAccountRepository.findById(otherAccount.getId()).orElseThrow().isEmailVerified()).isFalse();
        assertThat(readVerificationToken(otherEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldResendAfterExpirationUsingNewLogin() throws Exception {
        var account = registerAccount();
        var expiredEmail = awaitEmail();
        when(clock.instant()).thenReturn(expiredEmail.expiresAt().plusSeconds(1));
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));

        mockMvc.perform(post(RESEND_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isAccepted());
        var resentEmail = awaitEmail();
        performVerification(expiredEmail.rawToken()).andExpect(status().isBadRequest());
        performVerification(resentEmail.rawToken()).andExpect(status().isNoContent());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isTrue();
    }

    @Test
    void shouldNotSendAnotherEmailAfterAccountWasVerified() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        performVerification(verificationEmail.rawToken()).andExpect(status().isNoContent());
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));

        mockMvc.perform(post(RESEND_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isAccepted());

        verify(emailVerificationEmailSender, times(1)).sendEmailVerification(anyString(), anyString(),
                any(Instant.class));
        assertThat(emailVerificationTokenRepository.findAll()).isEmpty();
    }

    @Test
    void shouldRequireAuthenticationToResendVerification() throws Exception {
        mockMvc.perform(post(RESEND_PATH)).andExpect(status().isUnauthorized());

        verifyNoInteractions(emailVerificationEmailSender);
    }

    /*
     * Transactions and purpose isolation
     */

    @Test
    void shouldNotPersistAccountOrSendEmailWhenRegistrationRollsBack() {
        String email = UUID.randomUUID() + "@example.com";

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(transactionStatus -> {
            authService.register(new RegisterRequest(email, PASSWORD, "Test Customer"));
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        assertThat(userAccountRepository.existsByEmail(email)).isFalse();
        assertThat(customerRepository.existsByEmail(email)).isFalse();
        assertThat(emailVerificationTokenRepository.findAll()).isEmpty();
        verifyNoInteractions(emailVerificationEmailSender);
    }

    @Test
    void shouldRestoreAccountAndVerificationLinkWhenConsumptionFails() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new DataAccessResourceFailureException("Link consumption failed after executing.");
        }).when(emailVerificationTokenRepository).deleteAllByAccountId(account.getId());

        performVerification(verificationEmail.rawToken()).andExpect(status().isInternalServerError());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isFalse();
        assertThat(readVerificationToken(verificationEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldNotAcceptVerificationTokenAsPasswordRecoveryTokenOrRecoveryTokenAsVerificationToken() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        String resetRawToken = "reset-" + UUID.randomUUID();
        String resetHash = calculateSha256Hash(resetRawToken);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            passwordResetTokenRepository.saveAndFlush(PasswordResetTokenEntity.builder()
                    .account(userAccountRepository.findById(account.getId()).orElseThrow())
                    .tokenHash(resetHash).expiresAt(FIXED_TIME.plusSeconds(900)).build());
        });

        mockMvc.perform(post("/api/v1/auth/reset-password").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        new ResetPasswordRequest(verificationEmail.rawToken(), "new-secure-password"))))
                .andExpect(status().isBadRequest());
        performVerification(resetRawToken).andExpect(status().isBadRequest());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isFalse();
        assertThat(passwordResetTokenRepository.findByTokenHash(resetHash)).isPresent();
        assertThat(readVerificationToken(verificationEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldAllowOnlyOneConcurrentConfirmationOfSameLink() throws Exception {
        var account = registerAccount();
        var verificationEmail = awaitEmail();
        String tokenHash = calculateSha256Hash(verificationEmail.rawToken());
        var initialReads = new CountDownLatch(2);
        var originalRepositoryAnswer = mockingDetails(emailVerificationTokenRepository)
                .getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            var tokenSnapshot = originalRepositoryAnswer.answer(invocation);
            initialReads.countDown();
            assertThat(initialReads.await(10, TimeUnit.SECONDS)).isTrue();
            return tokenSnapshot;
        }).when(emailVerificationTokenRepository).findByTokenHash(tokenHash);
        var verificationExecutor = Executors.newFixedThreadPool(2);
        try {
            var firstConfirmation = verificationExecutor.submit(() -> tryVerification(verificationEmail.rawToken()));
            var secondConfirmation = verificationExecutor.submit(() -> tryVerification(verificationEmail.rawToken()));
            assertThat(
                    List.of(firstConfirmation.get(20, TimeUnit.SECONDS), secondConfirmation.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            verificationExecutor.shutdownNow();
            assertThat(verificationExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isTrue();
        assertVerificationTokenDeleted(verificationEmail.rawToken());
    }

    private boolean tryVerification(String rawToken) {
        try {
            emailVerificationService.verifyEmail(rawToken);
            return true;
        } catch (InvalidEmailVerificationTokenException exception) {
            return false;
        }
    }

    private UserAccountEntity registerAccount() {
        var accountResponse = authService
                .register(new RegisterRequest(UUID.randomUUID() + "@example.com", PASSWORD, "Test Customer"));
        return trackAccount(accountResponse.id());
    }

    private UserAccountEntity trackAccount(UUID accountId) {
        accountIds.add(accountId);
        var account = userAccountRepository.findById(accountId).orElseThrow();
        customerIds.add(account.getCustomerId());
        return account;
    }

    private EmailVerificationRequested awaitEmail() throws Exception {
        var verificationEmail = deliveredEmails.poll(5, TimeUnit.SECONDS);
        assertThat(verificationEmail).as("Verification email must be sent after commit").isNotNull();
        return verificationEmail;
    }

    private ResultActions performVerification(String rawToken) throws Exception {
        return mockMvc.perform(post(VERIFY_PATH).with(fromTestClient()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new VerifyEmailRequest(rawToken))));
    }

    private EmailVerificationTokenEntity readVerificationToken(String rawToken) throws Exception {
        return emailVerificationTokenRepository.findByTokenHash(calculateSha256Hash(rawToken)).orElseThrow();
    }

    private void assertVerificationTokenDeleted(String rawToken) throws Exception {
        assertThat(emailVerificationTokenRepository.findByTokenHash(calculateSha256Hash(rawToken))).isEmpty();
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8)));
    }

    private UUID persistOrderWithProduct(UUID customerId) {
        return transactionTemplate.execute(transactionStatus -> {
            String sku = "SKU-" + UUID.randomUUID();
            var product = productRepository.saveAndFlush(ProductEntity.builder().sku(sku).name("Test Product")
                    .description("Description").price(new BigDecimal("10.00")).quantity(5L).currency(Currency.MXN)
                    .active(true).build());
            productIds.add(product.getId());
            var order = orderRepository.saveAndFlush(OrderEntity.builder().customerId(customerId).currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder().sku(sku).description("Description")
                            .unitPrice(new BigDecimal("10.00"))
                            .quantity(2L).build())
                    .build());
            orderIds.add(order.getId());
            return order.getId();
        });
    }

    private RequestPostProcessor fromTestClient() {
        return request -> {
            request.setRemoteAddr(testClientAddress);
            return request;
        };
    }
}
