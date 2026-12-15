package com.example.orders.domain;

public enum OrderStatus {
    /** Persisted, reservation not yet answered by Inventory. */
    PENDING,
    /** Every item was reserved; order.created.v1 is queued in the outbox. */
    CONFIRMED,
    /** Inventory refused the reservation (insufficient stock or unknown product). Nothing was reserved. */
    REJECTED,
    /** Inventory could not be reached; the outcome of the reservation is unknown. */
    FAILED,
    /** Cancellation was accepted and Orders is waiting for Inventory to confirm the release. */
    CANCELLATION_PENDING,
    /** Inventory released the reservation; order.cancelled.v1 is queued in the outbox. */
    CANCELLED
}
