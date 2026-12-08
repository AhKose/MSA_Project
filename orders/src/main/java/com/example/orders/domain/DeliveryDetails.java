package com.example.orders.domain;

/**
 * Checkout contact and delivery details. Owned by Orders; stored in {@code order_delivery_details};
 * deliberately not part of order.created.v1 and not returned by {@code GET /api/orders/{id}}.
 */
public record DeliveryDetails(String customerName, String email, String addressLine1, String addressLine2,
                              String city, String postalCode, String country) {
}
