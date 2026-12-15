package com.example.notifications.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * @param eventId        the event that created the notification (stable identity, also after enrichment)
 * @param deliveryOption STANDARD or EXPRESS for an ORDER_CONFIRMED notification once order.created.v2 was processed;
 *                       null otherwise (only v1 processed, older producer, or another type)
 */
public record Notification(UUID id, UUID orderId, UUID eventId, String type, String channel, String message,
                           Instant eventOccurredAt, Instant createdAt, String deliveryOption) {

    /** A notification without delivery option (order.created.v1, order.cancelled.v1). */
    public Notification(UUID id, UUID orderId, UUID eventId, String type, String channel, String message,
                        Instant eventOccurredAt, Instant createdAt) {
        this(id, orderId, eventId, type, channel, message, eventOccurredAt, createdAt, null);
    }
}
