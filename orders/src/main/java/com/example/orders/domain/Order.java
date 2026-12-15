package com.example.orders.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** @param deliveryOption chosen at checkout; STANDARD for orders created without one */
public record Order(UUID id, OrderStatus status, String rejectionReason, Instant createdAt, Instant updatedAt,
                    List<OrderLine> items, DeliveryOption deliveryOption) {

    /** An order with the default delivery option (STANDARD). */
    public Order(UUID id, OrderStatus status, String rejectionReason, Instant createdAt, Instant updatedAt,
                 List<OrderLine> items) {
        this(id, status, rejectionReason, createdAt, updatedAt, items, DeliveryOption.STANDARD);
    }

    public record OrderLine(String sku, int quantity) {
    }
}
