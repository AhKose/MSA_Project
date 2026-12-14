package com.example.inventory.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * @param status     {@code RESERVED} (holds stock) or {@code RELEASED} (stock returned after a full cancellation)
 * @param releasedAt when the reservation was released; null while it is {@code RESERVED}
 */
public record Reservation(UUID orderId, String status, Instant createdAt, Instant releasedAt, List<Line> items) {

    public static final String RESERVED = "RESERVED";
    public static final String RELEASED = "RELEASED";

    public record Line(String sku, int quantity) {
    }

    public record Shortage(String sku, int requested, int available) {
    }
}
