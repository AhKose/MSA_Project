package com.example.orders.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record Order(UUID id, OrderStatus status, String rejectionReason, Instant createdAt, Instant updatedAt,
                    List<OrderLine> items, DeliveryOption deliveryOption) {

    public record OrderLine(String sku, int quantity) {
    }
}
