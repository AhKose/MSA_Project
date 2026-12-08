package com.example.notifications.domain;

import java.time.Instant;
import java.util.UUID;

public record Notification(UUID id, UUID orderId, UUID eventId, String type, String channel, String message,
                           Instant eventOccurredAt, Instant createdAt) {
}
