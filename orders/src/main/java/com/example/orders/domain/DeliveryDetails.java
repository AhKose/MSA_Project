package com.example.orders.domain;

/**
 * Checkout contact and delivery details. Owned by Orders; contact and address are stored in
 * {@code order_delivery_details}, deliberately not part of any order.created event and not returned by
 * {@code GET /api/orders/{id}}. The delivery option is stored on the order itself ({@code orders.delivery_option}):
 * it is returned by {@code GET /api/orders/{id}} and published in order.created.v2.
 */
public record DeliveryDetails(String customerName, String email, String addressLine1, String addressLine2,
                              String city, String postalCode, String country, DeliveryOption deliveryOption) {

    /** Details with the default delivery option (STANDARD). */
    public DeliveryDetails(String customerName, String email, String addressLine1, String addressLine2,
                           String city, String postalCode, String country) {
        this(customerName, email, addressLine1, addressLine2, city, postalCode, country, DeliveryOption.STANDARD);
    }
}
