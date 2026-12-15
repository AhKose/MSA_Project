package com.example.notifications.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * @param eventId        the event that created this notification. For ORDER_CONFIRMED: whichever of order.created
 *                       v1 / v2 was processed first. Enrichment by the other version keeps the notification's identity.
 * @param deliveryOption ORDER_CONFIRMED only: STANDARD or EXPRESS once an order.created.v2 has been processed,
 *                       otherwise null
 */
public record Notification(UUID id, UUID orderId, UUID eventId, String type, String channel, String message,
                           Instant eventOccurredAt, Instant createdAt, String deliveryOption) {

    /** A notification without a delivery option. */
    public Notification(UUID id, UUID orderId, UUID eventId, String type, String channel, String message,
                        Instant eventOccurredAt, Instant createdAt) {
        this(id, orderId, eventId, type, channel, message, eventOccurredAt, createdAt, null);
    }
}
