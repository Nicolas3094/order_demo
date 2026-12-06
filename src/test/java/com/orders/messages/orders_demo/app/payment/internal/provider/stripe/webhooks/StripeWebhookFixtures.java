package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.core.io.ClassPathResource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stripe.Stripe;

/** Loads webhook fixtures and signs the final payload without contacting Stripe. */
public final class StripeWebhookFixtures {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private StripeWebhookFixtures() {
    }

    public static String readWebhookPayload(String filename) throws IOException {
        var resource = new ClassPathResource("stripe/webhooks/" + filename);
        try (var inputStream = resource.getInputStream()) {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Returns a fresh, editable event using the API version supported by the installed SDK. */
    public static ObjectNode succeededPaymentEvent(UUID paymentId) throws IOException {
        String payload = readWebhookPayload("payment-intent-succeeded.json");
        ObjectNode webhookEvent = (ObjectNode) OBJECT_MAPPER.readTree(payload);
        webhookEvent.put("api_version", Stripe.API_VERSION);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", paymentId.toString());
        return webhookEvent;
    }

    /** Returns a fresh expired-session event associated with the requested local attempt and checkout. */
    public static ObjectNode expiredCheckoutEvent(UUID paymentId, String checkoutId) throws IOException {
        String payload = readWebhookPayload("checkout-session-expired.json");
        ObjectNode webhookEvent = (ObjectNode) OBJECT_MAPPER.readTree(payload);
        webhookEvent.put("api_version", Stripe.API_VERSION);
        ObjectNode checkoutSession = (ObjectNode) webhookEvent.at("/data/object");
        checkoutSession.put("id", checkoutId);
        ObjectNode metadata = (ObjectNode) checkoutSession.get("metadata");
        metadata.put("paymentAttemptId", paymentId.toString());
        return webhookEvent;
    }

    public static ObjectNode failedAsyncEvent(UUID paymentId, String checkoutId) throws IOException {
        String payload = readWebhookPayload("checkout-session-async-payment-failed.json");
        ObjectNode webhookEvent = (ObjectNode) OBJECT_MAPPER.readTree(payload);
        webhookEvent.put("api_version", Stripe.API_VERSION);
        ObjectNode checkoutSession = (ObjectNode) webhookEvent.at("/data/object");
        checkoutSession.put("id", checkoutId);
        ObjectNode metadata = (ObjectNode) checkoutSession.get("metadata");
        metadata.put("paymentAttemptId", paymentId.toString());
        return webhookEvent;
    }

    /** Returns a fresh refund event with the requested type and local refund ID. */
    public static ObjectNode refundEvent(UUID paymentRefundId, String eventType) throws IOException {
        String payload = readWebhookPayload("refund-created.json");
        ObjectNode webhookEvent = (ObjectNode) OBJECT_MAPPER.readTree(payload);
        webhookEvent.put("api_version", Stripe.API_VERSION);
        webhookEvent.put("type", eventType);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentRefundId", paymentRefundId.toString());
        return webhookEvent;
    }

    public static String signPayload(String payload, String webhookSecret) throws GeneralSecurityException {
        return signPayload(payload, webhookSecret, Instant.now().getEpochSecond());
    }

    /** Signs exactly the supplied text; an explicit timestamp allows expiration tests without waiting. */
    public static String signPayload(String payload, String webhookSecret, long timestamp)
            throws GeneralSecurityException {
        var signatureAlgorithm = Mac.getInstance("HmacSHA256");
        signatureAlgorithm.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signedBytes = signatureAlgorithm.doFinal(
                (timestamp + "." + payload).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(signedBytes);
    }
}
