package com.example.orders.inventory;

import java.util.List;

/** Result of asking Inventory to reserve all items of an order (all-or-nothing). */
public sealed interface ReservationOutcome {

    record Reserved() implements ReservationOutcome {
    }

    record InsufficientStock(List<Shortage> shortages) implements ReservationOutcome {
    }

    record UnknownProducts(List<String> unknownSkus) implements ReservationOutcome {
    }

    record Shortage(String sku, int requested, int available) {
    }
}
