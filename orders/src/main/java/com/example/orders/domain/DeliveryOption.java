package com.example.orders.domain;

/** How a confirmed order is delivered. Chosen at checkout; STANDARD when not chosen (and for {@code POST /api/orders}). */
public enum DeliveryOption {
    STANDARD,
    EXPRESS
}
