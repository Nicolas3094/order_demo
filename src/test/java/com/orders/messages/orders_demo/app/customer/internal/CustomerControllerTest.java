package com.orders.messages.orders_demo.app.customer.internal;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Import;

import com.orders.messages.orders_demo.app.auth.internal.security.SecurityConfiguration;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.security.CustomerAccessPolicy;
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
import com.orders.messages.orders_demo.app.customer.api.CreateCustomerRequest;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerBlockedException;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerNotFoundException;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerStateException;

@WebMvcTest(CustomerController.class)
@Import({ SecurityConfiguration.class, AdminHttpTestConfiguration.class, CustomerAccessPolicy.class })
public class CustomerControllerTest {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AccessTokenService accessTokenService;

    @MockitoBean
    private CustomerService customerService;

    private static final String DEFAULT_EMAIL = "customer_email";
    private static final String DEFAULT_NAME = "customer_name";

    private UUID customerId;
    private CreateCustomerRequest validCreateCustomerRequest;

    @BeforeEach
    public void setup() {
        customerId = UUID.randomUUID();
        validCreateCustomerRequest = createValidRequest();
    }

    @Test
    public void getAllCustomers_ShouldReturn200() throws Exception {
        UUID customerId_2 = UUID.randomUUID();
        when(customerService.getAllCustomers())
                .thenReturn(List.of(createActiveCustomer(customerId), createActiveCustomer(customerId_2)));

        mvc.perform(get("/api/v1/customers")).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$[0].id").value(customerId.toString()))
                .andExpect(jsonPath("$[0].email").value(DEFAULT_EMAIL))
                .andExpect(jsonPath("$[0].name").value(DEFAULT_NAME))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$[1].id").value(customerId_2.toString()))
                .andExpect(jsonPath("$[1].email").value(DEFAULT_EMAIL))
                .andExpect(jsonPath("$[1].name").value(DEFAULT_NAME))
                .andExpect(jsonPath("$[1].status").value("ACTIVE"));
        verify(customerService).getAllCustomers();
    }

    @Test
    public void getCustomer_ShouldReturn200() throws Exception {
        CustomerResponse customer = createActiveCustomer(customerId);
        when(customerService.getCustomer(customerId)).thenReturn(customer);

        mvc.perform(get("/api/v1/customers/{id}", customerId)).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(customerId.toString()))
                .andExpect(jsonPath("$.email").value(DEFAULT_EMAIL))
                .andExpect(jsonPath("$.name").value(DEFAULT_NAME))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        verify(customerService).getCustomer(customerId);
    }

    @Test
    void getCustomer_WhenCustomerNotFound_ShouldReturn404() throws Exception {
        when(customerService.getCustomer(customerId))
                .thenThrow(new CustomerNotFoundException());

        mvc.perform(get("/api/v1/customers/{id}", customerId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Customer could not be found."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers/" + customerId));
        verify(customerService).getCustomer(customerId);
    }

    @Test
    public void createCustomer_WhenRequestIsValid_ShouldReturn201() throws Exception {
        CustomerResponse customer = createActiveCustomer(customerId);
        when(customerService.createCustomer(validCreateCustomerRequest)).thenReturn(customer);

        mvc.perform(post("/api/v1/customers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(validCreateCustomerRequest)))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(customerId.toString()))
                .andExpect(jsonPath("$.email").value(DEFAULT_EMAIL))
                .andExpect(jsonPath("$.name").value(DEFAULT_NAME))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        verify(customerService).createCustomer(validCreateCustomerRequest);
    }

    @Test
    public void createCustomer_WhenCustomerDoesNotExist_ShouldReturn404() throws Exception {
        when(customerService.createCustomer(validCreateCustomerRequest)).thenThrow(new CustomerNotFoundException());

        mvc.perform(post("/api/v1/customers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(validCreateCustomerRequest)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Customer could not be found."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers"));
        verify(customerService).createCustomer(validCreateCustomerRequest);
    }

    @Test
    public void createCustomer_WhenValidationFailsWithNullEmail_ShouldReturn400() throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest(null, DEFAULT_NAME);

        mvc.perform(post("/api/v1/customers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Customer email is required."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers"));
        verify(customerService, never()).createCustomer(any(CreateCustomerRequest.class));
    }

    @Test
    public void createCustomer_WhenValidationFailsWithNullName_ShouldReturn400() throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest(DEFAULT_EMAIL, null);

        mvc.perform(post("/api/v1/customers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Customer name is required."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers"));
        verify(customerService, never()).createCustomer(any(CreateCustomerRequest.class));
    }

    @Test
    public void activateCustomer_ShouldReturn200() throws Exception {
        CustomerResponse customer = createActiveCustomer(customerId);
        when(customerService.activateCustomer(customerId)).thenReturn(customer);

        mvc.perform(patch("/api/v1/customers/{id}/activate", customerId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(customerId.toString()))
                .andExpect(jsonPath("$.email").value(DEFAULT_EMAIL))
                .andExpect(jsonPath("$.name").value(DEFAULT_NAME))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        verify(customerService).activateCustomer(customerId);
    }

    @Test
    public void activateCustomer_WhenCustomerIdNotFound_ShouldReturn404() throws Exception {
        when(customerService.activateCustomer(customerId)).thenThrow(new CustomerNotFoundException());

        mvc.perform(patch("/api/v1/customers/{id}/activate", customerId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Customer could not be found."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers/" + customerId + "/activate"));
        verify(customerService).activateCustomer(customerId);
    }

    @Test
    public void activateCustomer_WhenCustomerIsAlreadyActive_ShouldReturn409() throws Exception {
        when(customerService.activateCustomer(customerId))
                .thenThrow(new CustomerStateException("Customer is already active."));

        mvc.perform(patch("/api/v1/customers/{id}/activate", customerId))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.message").value("Customer is already active."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers/" + customerId + "/activate"));
    }

    @Test
    public void blockCustomer_ShouldReturn200() throws Exception {
        CustomerResponse customer = createBlockedCustomer(customerId);
        when(customerService.deactivateCustomer(customerId)).thenReturn(customer);

        mvc.perform(patch("/api/v1/customers/{id}/block", customerId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(customerId.toString()))
                .andExpect(jsonPath("$.email").value(DEFAULT_EMAIL))
                .andExpect(jsonPath("$.name").value(DEFAULT_NAME))
                .andExpect(jsonPath("$.status").value("BLOCKED"));
        verify(customerService).deactivateCustomer(customerId);
    }

    @Test
    public void blockCustomer_WhenCustomerIdNotFound_ShouldReturn404() throws Exception {
        when(customerService.deactivateCustomer(customerId)).thenThrow(new CustomerNotFoundException());

        mvc.perform(patch("/api/v1/customers/{id}/block", customerId))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Customer could not be found."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers/" + customerId + "/block"));
        verify(customerService).deactivateCustomer(customerId);
    }

    @Test
    public void blockCustomer_WhenCustomerIsAlreadyBlocked_ShouldReturn409() throws Exception {
        when(customerService.deactivateCustomer(customerId))
                .thenThrow(new CustomerBlockedException());

        mvc.perform(patch("/api/v1/customers/{id}/block", customerId))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.message").value("Blocked customer cannot be modified."))
                .andExpect(jsonPath("$.path").value("/api/v1/customers/" + customerId + "/block"));
    }

    private static CreateCustomerRequest createValidRequest() {
        return new CreateCustomerRequest(DEFAULT_EMAIL, DEFAULT_NAME);
    }

    private static CustomerResponse createActiveCustomer(UUID customerId) {
        return CustomerResponse.builder()
                .id(customerId)
                .email(DEFAULT_EMAIL)
                .name(DEFAULT_NAME)
                .status(CustomerStatus.ACTIVE)
                .build();
    }

    private static CustomerResponse createBlockedCustomer(UUID customerId) {
        return CustomerResponse.builder()
                .id(customerId)
                .email(DEFAULT_EMAIL)
                .name(DEFAULT_NAME)
                .status(CustomerStatus.BLOCKED)
                .build();
    }

}
