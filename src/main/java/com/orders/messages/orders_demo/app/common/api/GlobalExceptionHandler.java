package com.orders.messages.orders_demo.app.common.api;

import java.time.Instant;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import jakarta.persistence.OptimisticLockException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.orders.messages.orders_demo.app.auth.internal.exceptions.EmailAlreadyRegisteredException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.AuthRateLimitExceededException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.EmailNotFoundException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordChangeException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordResetTokenException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidEmailVerificationTokenException;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerNotFoundException;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderItemStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderItemNotFoundException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InvalidProductException;
import com.orders.messages.orders_demo.app.product.internal.exceptions.ProductNotFoundException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Global exception handler for the REST API.
 * <p>
 * Centralizes the translation of application exceptions into standardized
 * HTTP responses, ensuring consistent error payloads across all endpoints.
 * </p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler({
            MissingRequestHeaderException.class,
            HttpMessageNotReadableException.class
    })
    public ResponseEntity<ErrorResponse> handleMalformedRequest(
            RuntimeException exception, HttpServletRequest request) {
        return handleBadRequest(exception, request);
    }

    @ExceptionHandler(InvalidWebhookSignatureException.class)
    public ResponseEntity<ErrorResponse> handleInvalidWebhookSignatureException(
            InvalidWebhookSignatureException exception, HttpServletRequest request) {
        return handleBadRequest(exception, request);
    }

    @ExceptionHandler(PaymentProviderException.class)
    public ResponseEntity<ErrorResponse> handlePaymentProviderException(
            PaymentProviderException exception, HttpServletRequest request) {
        return handleBadGatewayException(exception, request);
    }

    @ExceptionHandler(AuthRateLimitExceededException.class)
    public ResponseEntity<ErrorResponse> handleAuthRateLimitExceeded(
            AuthRateLimitExceededException exception, HttpServletRequest request) {
        var errorResponse = new ErrorResponse(Instant.now(), HttpStatus.TOO_MANY_REQUESTS.value(),
                HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase(), exception.getMessage(), request.getRequestURI());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(exception.getRetryAfterSeconds()))
                .body(errorResponse);
    }

    @ExceptionHandler(InvalidEmailVerificationTokenException.class)
    public ResponseEntity<ErrorResponse> handleInvalidEmailVerificationToken(
            InvalidEmailVerificationTokenException exception, HttpServletRequest request) {
        return handleBadRequest(exception, request);
    }

    @ExceptionHandler(InvalidPasswordResetTokenException.class)
    public ResponseEntity<ErrorResponse> handleInvalidPasswordResetToken(
            InvalidPasswordResetTokenException exception, HttpServletRequest request) {
        return handleBadRequest(exception, request);
    }

    @ExceptionHandler(InvalidPasswordChangeException.class)
    public ResponseEntity<ErrorResponse> handleInvalidPasswordChange(
            InvalidPasswordChangeException exception, HttpServletRequest request) {
        return handleBadRequest(exception, request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDeniedException(
            AccessDeniedException e, HttpServletRequest request) {
        return handleForbidden(e, request);
    }

    /**
     * Handles requests for non-existing customers.
     *
     * @param e       the thrown {@link InvalidCredentialsException}.
     * @param request the current HTTP request.
     * @return a {@code 401 Unauthorized} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(InvalidCredentialsException.class)
    public ResponseEntity<ErrorResponse> handleInvalidCredentials(
            InvalidCredentialsException e, HttpServletRequest request) {
        return handleUnauthorized(e, request);
    }

    /**
     * Handles requests for non-existing customers.
     *
     * @param e       the thrown {@link CustomerNotFoundException}.
     * @param request the current HTTP request.
     * @return a {@code 404 Not Found} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(CustomerNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleCustomerNotFound(
            CustomerNotFoundException e, HttpServletRequest request) {
        return handleNotFound(e, request);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleMethodArgumentTypeMismatchException(
            MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        return handleBadRequest(e, request);
    }

    /**
     * Handles requests for non-existing orders.
     *
     * @param e       the thrown {@link OrderNotFoundException}.
     * @param request the current HTTP request.
     * @return a {@code 404 Not Found} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(OrderNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleOrderNotFound(
            OrderNotFoundException e, HttpServletRequest request) {
        return handleNotFound(e, request);
    }

    /**
     * Handles requests for non-existing order items
     *
     * @param e       the thrown {@link OrderItemNotFoundException}.
     * @param request the current HTTP request.
     * @return a {@code 404 Not Found} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(OrderItemNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleOrderNotFound(
            OrderItemNotFoundException e, HttpServletRequest request) {
        return handleNotFound(e, request);
    }

    /**
     * Handles generic requests for invalid order states.
     *
     * @param e       the thrown {@link InvalidOrderStateException}.
     * @param request the current HTTP request.
     * @return a {@code 409 Conflict} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(InvalidOrderStateException.class)
    public ResponseEntity<ErrorResponse> handleInvalidOrderState(
            InvalidOrderStateException e, HttpServletRequest request) {
        return handleInvalid(e, request);
    }

    /**
     * Handles Paytment Not Found Exception.
     *
     * @param e       the thrown {@link PaymentNotFoundException}.
     * @param request the current HTTP request.
     * @return a {@code 409 Conflict} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(PaymentNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleInvalidInvalidPaymentState(
            PaymentNotFoundException e, HttpServletRequest request) {
        return handleNotFound(e, request);
    }

    @ExceptionHandler(ProductNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleProductNotFoundException(
            ProductNotFoundException e, HttpServletRequest request) {
        return handleNotFound(e, request);
    }

    @ExceptionHandler(EmailNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleEmailNotFoundException(
            EmailNotFoundException e, HttpServletRequest request) {
        return handleNotFound(e, request);
    }

    @ExceptionHandler(InvalidPaymentStateException.class)
    public ResponseEntity<ErrorResponse> handleInvalidInvalidPaymentState(
            InvalidPaymentStateException e, HttpServletRequest request) {
        return handleInvalid(e, request);
    }

    @ExceptionHandler(InvalidOrderItemStateException.class)
    public ResponseEntity<ErrorResponse> handleInvalidOrderItemStateException(
            InvalidOrderItemStateException e, HttpServletRequest request) {
        return handleInvalid(e, request);
    }

    @ExceptionHandler(InvalidProductException.class)
    public ResponseEntity<ErrorResponse> handleInvalidProductException(
            InvalidProductException e, HttpServletRequest request) {
        return handleInvalid(e, request);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrityViolationException(
            DataIntegrityViolationException e, HttpServletRequest request) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof ConstraintViolationException constraintViolation
                    && "uk_provider_provider_ref".equals(constraintViolation.getConstraintName())) {
                ErrorResponse response = new ErrorResponse(
                        Instant.now(), HttpStatus.CONFLICT.value(), HttpStatus.CONFLICT.getReasonPhrase(),
                        "A successful payment has the same provider reference.", request.getRequestURI());
                return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
            }
            cause = cause.getCause();
        }

        return handleUnexpectedException(e, request);
    }

    /**
     * Handles generic requests for invalid customer states.
     *
     * @param e       the thrown {@link CustomerStateException}.
     * @param request the current HTTP request.
     * @return a {@code 409 Conflict} response containing the standardized error
     *         payload.
     */
    @ExceptionHandler(CustomerStateException.class)
    public ResponseEntity<ErrorResponse> handleInvalidCustomertate(
            CustomerStateException e, HttpServletRequest request) {
        return handleInvalid(e, request);
    }

    /**
     * Returns 409 Conflict when an email is already registered.
     *
     * @param e       the registration conflict
     * @param request the current HTTP request
     * @return the standardized error response
     */
    @ExceptionHandler(EmailAlreadyRegisteredException.class)
    public ResponseEntity<ErrorResponse> handleEmailAlreadyRegistered(
            EmailAlreadyRegisteredException e, HttpServletRequest request) {
        return handleInvalid(e, request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(
            MethodArgumentNotValidException e,
            HttpServletRequest request) {

        var fieldErrors = e.getBindingResult().getFieldErrors();

        String message = fieldErrors.stream()
                .filter(fieldError -> "NotBlank".equals(fieldError.getCode()))
                .findFirst()
                .or(() -> fieldErrors.stream().findFirst())
                .map(FieldError::getDefaultMessage)
                .orElse("Bad request.");

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.BAD_REQUEST.value(),
                HttpStatus.BAD_REQUEST.getReasonPhrase(),
                message,
                request.getRequestURI());

        return ResponseEntity.badRequest().body(response);
    }

    @ExceptionHandler({ OptimisticLockingFailureException.class, OptimisticLockException.class })
    public ResponseEntity<ErrorResponse> handleOptimisticLock(Exception exception, HttpServletRequest request) {
        ErrorResponse response = new ErrorResponse(
                Instant.now(), HttpStatus.CONFLICT.value(), HttpStatus.CONFLICT.getReasonPhrase(),
                "Resource was modified by another transaction. Please retry.", request.getRequestURI());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
    }

    /**
     * Handles unexpected exceptions not explicitly mapped by the application.
     *
     * @param e       the unexpected exception.
     * @param request the current HTTP request.
     * @return a {@code 500 Internal Server Error} response containing the
     *         standardized error payload.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpectedException(
            Exception e, HttpServletRequest request) {

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                HttpStatus.INTERNAL_SERVER_ERROR.getReasonPhrase(),
                "Unexpected server error.",
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(response);
    }

    /**
     * Handles generic requests for conflict errors.
     *
     * @param e       the thrown {@link OrderNotFoundException}.
     * @param request the current HTTP request.
     * @return a {@code 409 Conflict} response containing the standardized error
     *         payload.
     */
    public static ResponseEntity<ErrorResponse> handleInvalid(RuntimeException e, HttpServletRequest request) {
        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.CONFLICT.value(),
                HttpStatus.CONFLICT.getReasonPhrase(),
                e.getMessage(),
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(response);
    }

    /**
     * Handles generic requests for non-existing objects.
     *
     * @param e       the runtime generic exception.
     * @param request the current HTTP request.
     * @return a {@code 404 Not Found} response containing the standardized error
     *         payload.
     */
    private static ResponseEntity<ErrorResponse> handleNotFound(RuntimeException e, HttpServletRequest request) {
        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.NOT_FOUND.value(),
                HttpStatus.NOT_FOUND.getReasonPhrase(),
                e.getMessage(),
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(response);
    }

    /**
     * Handles generic requests for non-existing objects.
     *
     * @param e       the runtime generic exception.
     * @param request the current HTTP request.
     * @return a {@code 400 Bad request} response containing the standardized error
     *         payload.
     */
    private static ResponseEntity<ErrorResponse> handleBadRequest(RuntimeException e, HttpServletRequest request) {
        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.BAD_REQUEST.value(),
                HttpStatus.BAD_REQUEST.getReasonPhrase(),
                e.getMessage(),
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(response);
    }

    /**
     * Handles generic requests for unauthorized request.
     *
     * @param e       the runtime generic exception.
     * @param request the current HTTP request.
     * @return a {@code 401 Unauthorized} response containing the standardized error
     *         payload.
     */
    private static ResponseEntity<ErrorResponse> handleUnauthorized(RuntimeException e, HttpServletRequest request) {
        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.UNAUTHORIZED.value(),
                HttpStatus.UNAUTHORIZED.getReasonPhrase(),
                e.getMessage(),
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(response);
    }

    /**
     * Handles generic forbidden requests.
     *
     * @param e       the runtime generic exception.
     * @param request the current HTTP request.
     * @return a {@code 403 Forbidden} response containing the standardized error
     *         payload.
     */
    private static ResponseEntity<ErrorResponse> handleForbidden(RuntimeException e, HttpServletRequest request) {
        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.FORBIDDEN.value(),
                HttpStatus.FORBIDDEN.getReasonPhrase(),
                e.getMessage(),
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(response);
    }

    /**
     * Handles generic bad gateway responses.
     *
     * @param e       the runtime generic exception.
     * @param request the current HTTP request.
     * @return a {@code 502 Bad Gateway} response containing the standardized error
     *         payload.
     */
    private static ResponseEntity<ErrorResponse> handleBadGatewayException(
            Exception e, HttpServletRequest request) {

        ErrorResponse response = new ErrorResponse(
                Instant.now(),
                HttpStatus.BAD_GATEWAY.value(),
                HttpStatus.BAD_GATEWAY.getReasonPhrase(),
                "Bad gateway.",
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(response);
    }

}