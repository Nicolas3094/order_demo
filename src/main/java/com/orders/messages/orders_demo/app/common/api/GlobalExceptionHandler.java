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
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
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
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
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
            InvalidWebhookPayloadException.class,
            MissingRequestHeaderException.class,
            HttpMessageNotReadableException.class,
            InvalidWebhookSignatureException.class,
            InvalidEmailVerificationTokenException.class,
            InvalidPasswordResetTokenException.class,
            InvalidPasswordChangeException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<ErrorResponse> handleBadRequestExceptions(
            Exception exception, HttpServletRequest request) {
        return handleBadRequest(exception, request);
    }

    @ExceptionHandler({
            EmailNotFoundException.class,
            ProductNotFoundException.class,
            PaymentNotFoundException.class,
            OrderItemNotFoundException.class,
            OrderNotFoundException.class,
            CustomerNotFoundException.class,
            PaymentRefundNotFoundException.class
    })
    public ResponseEntity<ErrorResponse> handleNotFoundExceptions(
            RuntimeException exception, HttpServletRequest request) {
        return handleNotFound(exception, request);
    }

    @ExceptionHandler({
            EmailAlreadyRegisteredException.class,
            CustomerStateException.class,
            InvalidProductException.class,
            InvalidOrderItemStateException.class,
            InvalidPaymentStateException.class,
            InvalidOrderStateException.class
    })
    public ResponseEntity<ErrorResponse> handleInvalidExceptions(
            RuntimeException exception, HttpServletRequest request) {
        return handleInvalid(exception, request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleForbiddenExceptions(
            RuntimeException e, HttpServletRequest request) {
        return handleForbidden(e, request);
    }

    @ExceptionHandler(PaymentProviderException.class)
    public ResponseEntity<ErrorResponse> handleBadGatewayExceptions(
            RuntimeException exception, HttpServletRequest request) {
        return handleBadGatewayException(exception, request);
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    public ResponseEntity<ErrorResponse> handleUnauthorizedExceptions(
            RuntimeException e, HttpServletRequest request) {
        return handleUnauthorized(e, request);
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

    /** Returns 405 and the allowed methods when a route does not support the requested HTTP method. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException exception, HttpServletRequest request) {
        var response = new ErrorResponse(
                Instant.now(),
                HttpStatus.METHOD_NOT_ALLOWED.value(),
                HttpStatus.METHOD_NOT_ALLOWED.getReasonPhrase(),
                exception.getMessage(),
                request.getRequestURI());

        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .headers(exception.getHeaders())
                .body(response);
    }

    /** Returns 404 when no endpoint or static resource matches the requested path. */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleMissingResource(
            NoResourceFoundException exception, HttpServletRequest request) {
        var response = new ErrorResponse(
                Instant.now(), HttpStatus.NOT_FOUND.value(), HttpStatus.NOT_FOUND.getReasonPhrase(),
                "Resource could not be found.", request.getRequestURI());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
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
    private static ResponseEntity<ErrorResponse> handleBadRequest(Exception e, HttpServletRequest request) {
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