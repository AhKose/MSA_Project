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
    /**
     * Was CONFIRMED; full cancellation is durably accepted, but Inventory has not yet confirmed the release
     * (it was unavailable or its answer was lost). Orders retries until it has. No event is published yet.
     */
    CANCELLATION_PENDING,
    /** Inventory confirmed the release of the whole reservation; order.cancelled.v1 is queued in the outbox. */
    CANCELLED
}
