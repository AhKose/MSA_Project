package com.example.notifications.domain;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

public record Notification(UUID id, UUID orderId, UUID eventId, String type, String channel, String message,
                           Instant eventOccurredAt, Instant createdAt,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String deliveryOption) {
}
