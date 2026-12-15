package com.example.orders.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record Order(UUID id, OrderStatus status, String rejectionReason, Instant createdAt, Instant updatedAt,
                    List<OrderLine> items, DeliveryOption deliveryOption) {

    /** Orders without an explicit choice (legacy POST /api/orders, orders from before delivery options) are STANDARD. */
    public Order(UUID id, OrderStatus status, String rejectionReason, Instant createdAt, Instant updatedAt,
                 List<OrderLine> items) {
        this(id, status, rejectionReason, createdAt, updatedAt, items, DeliveryOption.STANDARD);
    }

    public record OrderLine(String sku, int quantity) {
    }
}
