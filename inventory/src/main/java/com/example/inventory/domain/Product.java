package com.example.inventory.domain;

/**
 * Product record owned by Inventory.
 *
 * @param description catalog description (plain text)
 * @param imageUrl    path of the product image served by the web layer, e.g. {@code /images/products/kb-001.svg}
 * @param imageAlt    alternative text for the image
 * @param available   units that can still be reserved (informational for the catalog; reservations decide)
 * @param reserved    units currently held by reservations (informational)
 */
public record Product(String sku, String name, String description, String imageUrl, String imageAlt,
                      int available, int reserved) {
}
