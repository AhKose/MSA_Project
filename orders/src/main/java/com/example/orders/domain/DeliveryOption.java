package com.example.orders.domain;

/** Delivery speed chosen at checkout. Stored with the order; published in order.created.v2 (not in v1). */
public enum DeliveryOption {
    STANDARD,
    EXPRESS
}
