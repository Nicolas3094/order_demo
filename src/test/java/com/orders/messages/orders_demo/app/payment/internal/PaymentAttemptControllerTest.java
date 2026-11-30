package com.orders.messages.orders_demo.app.payment.internal;

import jakarta.persistence.OptimisticLockException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Import;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.auth.internal.security.SecurityConfiguration;
import com.orders.messages.orders_demo.app.auth.internal.security.CustomerAccessPolicy;
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.security.AdminHttpTestConfiguration;

import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentFailedRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentSucceededRequest;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

@WebMvcTest(PaymentAttemptController.class)
@Import({ SecurityConfiguration.class, AdminHttpTestConfiguration.class, CustomerAccessPolicy.class })
public class PaymentAttemptControllerTest {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AccessTokenService accessTokenService;

    @MockitoBean
    private PaymentAttemptService paymentAttemptService;
    @MockitoBean
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @MockitoBean
    private PaymentAttemptCreationService paymentAttemptCreationService;

    @MockitoBean
    private OrderInternalApi orderInternalApi;

    private UUID orderId;
    private UUID paymentId;
    private UUID customerId;

    private static final String DEFAULT_IDEMPOTENCY_KEY = "idempotency_key";
    private static final String DEFAULT_PROVIDER_REF = "provider_ref";

    @BeforeEach
    public void setup() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        lenient().when(orderInternalApi.getOrderById(orderId)).thenReturn(
                OrderResponse.builder().setId(orderId).customerId(UUID.randomUUID()).build());
    }

    @Test
    void markAsSucceeded_WhenProviderReferenceConstraintIsViolated_ShouldReturn409WithBusinessMessage()
            throws Exception {
        var referenceConflict = createConstraintViolation("uk_provider_provider_ref");

        assertPaymentSuccessError(referenceConflict, HttpStatus.CONFLICT,
                "A successful payment has the same provider reference.");
    }

    @Test
    void markAsSucceeded_WhenProviderReferenceConflictHasNestedCause_ShouldReturn409WithBusinessMessage()
            throws Exception {
        var constraintViolation = createConstraintViolation("uk_provider_provider_ref");
        var nestedReferenceConflict = new DataIntegrityViolationException("Internal SQL details.",
                new IllegalStateException("Transaction failed.", constraintViolation));

        assertPaymentSuccessError(nestedReferenceConflict, HttpStatus.CONFLICT,
                "A successful payment has the same provider reference.");
    }

    @Test
    void markAsSucceeded_WhenAnotherConstraintIsViolated_ShouldReturn500WithoutSqlDetails() throws Exception {
        var unrelatedConstraintViolation = createConstraintViolation("uk_idempotency_key");

        assertPaymentSuccessError(unrelatedConstraintViolation, HttpStatus.INTERNAL_SERVER_ERROR,
                "Unexpected server error.");
    }

    @Test
    void markAsSucceeded_WhenSqlMessageMentionsReferenceConstraintWithoutMetadata_ShouldReturn500() throws Exception {
        var unrelatedDatabaseFailure = new DataIntegrityViolationException(
                "SQL mentions uk_provider_provider_ref but does not report that constraint.",
                new SQLException("Internal SQL details: value too long.", "22001"));

        assertPaymentSuccessError(unrelatedDatabaseFailure, HttpStatus.INTERNAL_SERVER_ERROR,
                "Unexpected server error.");
    }

    @Test
    void markAsSucceeded_WhenIntegrityFailureHasNoCause_ShouldReturn500WithoutInternalDetails() throws Exception {
        var databaseFailureWithoutCause = new DataIntegrityViolationException("Internal SQL details.");

        assertPaymentSuccessError(databaseFailureWithoutCause, HttpStatus.INTERNAL_SERVER_ERROR,
                "Unexpected server error.");
    }

    private DataIntegrityViolationException createConstraintViolation(String constraintName) {
        var sqlException = new SQLException("Internal SQL details: duplicate key.", "23505");
        var constraintViolation = new ConstraintViolationException("Internal constraint details.", sqlException,
                constraintName);
        return new DataIntegrityViolationException("Internal database details.", constraintViolation);
    }

    private void assertPaymentSuccessError(DataIntegrityViolationException databaseFailure, HttpStatus expectedStatus,
            String expectedMessage) throws Exception {
        when(paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF))
                .thenThrow(databaseFailure);
        String paymentSuccessPath = "/api/v1/orders/" + orderId + "/payments/" + paymentId + "/succeeded";

        mvc.perform(patch(paymentSuccessPath)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentSucceededRequest(DEFAULT_PROVIDER_REF))))
                .andExpect(status().is(expectedStatus.value()))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(expectedStatus.value()))
                .andExpect(jsonPath("$.error").value(expectedStatus.getReasonPhrase()))
                .andExpect(jsonPath("$.message").value(expectedMessage))
                .andExpect(jsonPath("$.path").value(paymentSuccessPath));

        verify(paymentAttemptTransitionService).markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF);
    }

    @Test
    void startProcessing_WhenJpaVersionIsStale_ShouldReturn409() throws Exception {
        when(paymentAttemptTransitionService.startProcessing(orderId, paymentId))
                .thenThrow(new OptimisticLockException("Stale payment"));

        mvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/processing", orderId, paymentId))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Resource was modified by another transaction. Please retry."));
    }

    @Test
    void startProcessing_WhenSpringReportsStaleVersion_ShouldReturn409() throws Exception {
        when(paymentAttemptTransitionService.startProcessing(orderId, paymentId))
                .thenThrow(new ObjectOptimisticLockingFailureException(PaymentAttemptEntity.class, paymentId));

        mvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/processing", orderId, paymentId))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Resource was modified by another transaction. Please retry."));
    }

    @Test
    public void getAllPayments_ShouldReturn200() throws Exception {
        PaymentAttemptResponse paymentAttempt1 = createPaymentAttempt(paymentId, orderId);
        PaymentAttemptResponse paymentAttempt2 = createPaymentAttempt(paymentId, orderId);
        when(paymentAttemptService.getAllPayments(orderId))
                .thenReturn(List.of(paymentAttempt1, paymentAttempt2));

        mvc.perform(get("/api/v1/orders/{orderId}/payments", orderId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(paymentId.toString()))
                .andExpect(jsonPath("$[0].provider").value("NONE"))
                .andExpect(jsonPath("$[0].idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$[0].status").value("CREATED"))
                .andExpect(jsonPath("$[1].id").value(paymentId.toString()))
                .andExpect(jsonPath("$[1].provider").value("NONE"))
                .andExpect(jsonPath("$[1].idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$[1].status").value("CREATED"));
        verify(paymentAttemptService).getAllPayments(orderId);
    }

    @Test
    public void getAllPayments_WhenOrderNotFound_ShouldReturn404() throws Exception {
        when(paymentAttemptService.getAllPayments(orderId)).thenThrow(new OrderNotFoundException());

        mvc.perform(get("/api/v1/orders/{orderId}/payments", orderId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Order could not be found."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + orderId + "/payments"));
        verify(paymentAttemptService).getAllPayments(orderId);
    }

    @Test
    public void getPayment_ShouldReturn200() throws Exception {
        PaymentAttemptResponse paymentAttempt = createPaymentAttempt(paymentId, orderId);
        when(paymentAttemptService.getPaymentAttempt(orderId, paymentId)).thenReturn(paymentAttempt);

        mvc.perform(get("/api/v1/orders/{orderId}/payments/{paymentId}", orderId, paymentId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("NONE"))
                .andExpect(jsonPath("$.idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$.status").value("CREATED"));
        verify(paymentAttemptService).getPaymentAttempt(orderId, paymentId);
    }

    @Test
    void getPayment_WhenPaymentNotFound_ShouldReturn404() throws Exception {
        when(paymentAttemptService.getPaymentAttempt(orderId, paymentId))
                .thenThrow(new PaymentNotFoundException());

        mvc.perform(get("/api/v1/orders/{orderId}/payments/{paymentId}", orderId, paymentId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Payment attempt not found."))
                .andExpect(jsonPath("$.path")
                        .value("/api/v1/orders/" + orderId + "/payments/" + paymentId));
    }

    @Test
    public void createPayment_WhenRequestIsValid_ShouldReturn201() throws Exception {
        CreatePaymentAttemptRequest request = new CreatePaymentAttemptRequest(
                PaymentProvider.NONE, DEFAULT_IDEMPOTENCY_KEY);
        PaymentAttemptResponse paymentAttempt = createPaymentAttempt(paymentId, orderId);
        when(paymentAttemptCreationService.createPaymentAttempt(orderId, request)).thenReturn(paymentAttempt);
        when(orderInternalApi.getOrderById(orderId)).thenReturn(
                OrderResponse.builder()
                        .setId(orderId)
                        .customerId(customerId)
                        .build());
        var authenticatedOwner = new AuthenticatedUser(
                UUID.randomUUID(),
                customerId,
                "owner@example.com",
                UserRole.CUSTOMER, true);
        var ownerAuthentication = new UsernamePasswordAuthenticationToken(
                authenticatedOwner,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")));

        mvc.perform(post("/api/v1/orders/{orderId}/payments", orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .with(authentication(ownerAuthentication))
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("NONE"))
                .andExpect(jsonPath("$.idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$.status").value("CREATED"));
        verify(paymentAttemptCreationService).createPaymentAttempt(orderId, request);
    }

    @Test
    void createPayment_WhenPaymentNotFound_ShouldReturn404() throws Exception {
        CreatePaymentAttemptRequest request = new CreatePaymentAttemptRequest(
                PaymentProvider.NONE, DEFAULT_IDEMPOTENCY_KEY);
        when(paymentAttemptCreationService.createPaymentAttempt(orderId, request))
                .thenThrow(new PaymentNotFoundException());
        when(orderInternalApi.getOrderById(orderId)).thenReturn(
                OrderResponse.builder()
                        .setId(orderId)
                        .customerId(customerId)
                        .build());
        var authenticatedOwner = new AuthenticatedUser(
                UUID.randomUUID(),
                customerId,
                "owner@example.com",
                UserRole.CUSTOMER, true);
        var ownerAuthentication = new UsernamePasswordAuthenticationToken(
                authenticatedOwner,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")));

        mvc.perform(post("/api/v1/orders/{orderId}/payments", orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .with(authentication(ownerAuthentication))
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Payment attempt not found."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + orderId + "/payments"));
    }

    @Test
    public void createPayment_WhenValidationFailsWithEmptyProvider_ShouldReturn400() throws Exception {
        CreatePaymentAttemptRequest request = new CreatePaymentAttemptRequest(
                null, DEFAULT_IDEMPOTENCY_KEY);
        PaymentAttemptResponse paymentAttempt = createPaymentAttempt(paymentId, orderId);
        when(paymentAttemptCreationService.createPaymentAttempt(orderId, request)).thenReturn(paymentAttempt);

        mvc.perform(post("/api/v1/orders/{orderId}/payments", orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Payment must have provider."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + orderId + "/payments"));
    }

    @Test
    public void createPayment_WhenValidationFailsWithEmptyIdempotencyKey_ShouldReturn400() throws Exception {
        CreatePaymentAttemptRequest request = new CreatePaymentAttemptRequest(
                PaymentProvider.NONE, null);
        PaymentAttemptResponse paymentAttempt = createPaymentAttempt(paymentId, orderId);
        when(paymentAttemptCreationService.createPaymentAttempt(orderId, request)).thenReturn(paymentAttempt);

        mvc.perform(post("/api/v1/orders/{orderId}/payments", orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Payment must have idempotency key."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + orderId + "/payments"));
    }

    @Test
    public void startProcessing_ShouldReturn200() throws Exception {
        PaymentAttemptResponse paymentAttempt = createPaymentAttemptWithStatus(paymentId, orderId,
                PaymentStatus.PROCESSING);
        when(paymentAttemptTransitionService.startProcessing(orderId, paymentId)).thenReturn(paymentAttempt);

        mvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/processing", orderId, paymentId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("NONE"))
                .andExpect(jsonPath("$.idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$.status").value("PROCESSING"));
        verify(paymentAttemptTransitionService).startProcessing(orderId, paymentId);
    }

    @Test
    public void markPaymentAsSucceeded_ShouldReturn200() throws Exception {
        PaymentSucceededRequest paymentSucceededRequest = new PaymentSucceededRequest(DEFAULT_PROVIDER_REF);
        PaymentAttemptResponse paymentAttempt = createPaymentAttemptWithStatus(paymentId, orderId,
                PaymentStatus.SUCCEEDED);
        when(paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF))
                .thenReturn(paymentAttempt);

        mvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/succeeded", orderId, paymentId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(paymentSucceededRequest)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("NONE"))
                .andExpect(jsonPath("$.idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        verify(paymentAttemptTransitionService).markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF);
    }

    @Test
    public void markPaymentAsFailed_ShouldReturn200() throws Exception {
        PaymentFailedRequest paymentFailedRequest = new PaymentFailedRequest(500, "Internal error.");
        PaymentAttemptResponse paymentAttempt = createPaymentAttemptWithStatus(paymentId, orderId,
                PaymentStatus.FAILED);
        when(paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 500, "Internal error."))
                .thenReturn(paymentAttempt);

        mvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/failed", orderId, paymentId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(paymentFailedRequest)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("NONE"))
                .andExpect(jsonPath("$.idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$.status").value("FAILED"));
        verify(paymentAttemptTransitionService).markAsFailed(orderId, paymentId, 500, "Internal error.");
    }

    @Test
    public void markPaymentAsCancelled_ShouldReturn200() throws Exception {
        PaymentAttemptResponse paymentAttempt = createPaymentAttemptWithStatus(paymentId, orderId,
                PaymentStatus.CANCELLED);
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId)).thenReturn(paymentAttempt);

        mvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/cancel", orderId, paymentId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("NONE"))
                .andExpect(jsonPath("$.idempotencyKey").value(DEFAULT_IDEMPOTENCY_KEY))
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
    }

    private static PaymentAttemptResponse createPaymentAttempt(UUID id, UUID orderId) {
        return PaymentAttemptResponse.builder()
                .id(id)
                .orderId(orderId)
                .provider(PaymentProvider.NONE)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY)
                .status(PaymentStatus.CREATED)
                .build();
    }

    private static PaymentAttemptResponse createPaymentAttemptWithStatus(UUID id, UUID orderId,
            PaymentStatus status) {
        return PaymentAttemptResponse.builder()
                .id(id)
                .orderId(orderId)
                .provider(PaymentProvider.NONE)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY)
                .status(status)
                .build();
    }

}
