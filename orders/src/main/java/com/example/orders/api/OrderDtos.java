package com.example.orders.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import com.example.orders.domain.Order;

/** Request/response bodies of contracts/openapi/orders-api.yaml. */
public final class OrderDtos {

    private OrderDtos() {
    }

    public record CreateOrderRequest(
            @NotEmpty @Size(max = 20) List<@Valid @jakarta.validation.constraints.NotNull OrderItem> items) {
    }

    public record OrderItem(
            @NotBlank @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9._-]+") String sku,
            @Min(1) @Max(1000) int quantity) {
    }

    /** @param deliveryOption STANDARD or EXPRESS (since Orders API 1.4.0; STANDARD for orders without a choice) */
    public record OrderResponse(UUID orderId, String status, String rejectionReason, Instant createdAt,
                                Instant updatedAt, List<OrderItem> items, String deliveryOption) {

        static OrderResponse from(Order o) {
            return new OrderResponse(o.id(), o.status().name(), o.rejectionReason(), o.createdAt(), o.updatedAt(),
                    o.items().stream().map(i -> new OrderItem(i.sku(), i.quantity())).toList(),
                    o.deliveryOption().name());
        }
    }
}
