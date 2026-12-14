package com.example.inventory.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** @param status {@link #RESERVED} while the stock is held, {@link #RELEASED} after a full cancellation */
public record Reservation(UUID orderId, String status, Instant createdAt, List<Line> items) {

    public static final String RESERVED = "RESERVED";
    public static final String RELEASED = "RELEASED";

    public record Line(String sku, int quantity) {
    }

    public record Shortage(String sku, int requested, int available) {
    }
}
