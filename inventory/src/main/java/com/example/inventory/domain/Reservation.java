package com.example.inventory.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record Reservation(UUID orderId, String status, Instant createdAt, List<Line> items) {

    public record Line(String sku, int quantity) {
    }

    public record Shortage(String sku, int requested, int available) {
    }
}
