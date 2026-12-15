package com.example.orders.outbox;

import java.util.List;
import java.util.UUID;

import com.example.orders.domain.Order;

/**
 * Wire format of the v2 order creation event: the v1 envelope and items plus the required {@code data.deliveryOption}.
 * Must stay identical to the closed schema contracts/events/order-created.v2.schema.json (checked by
 * OrderCreatedEventV2SchemaTest and by the black-box contract test against the payload actually published).
 * Published next to order.created.v1 (never instead of it) for every confirmed order, with its own eventId.
 */
public record OrderCreatedEventV2(
        String eventId,
        String eventType,
        int eventVersion,
        String occurredAt,
        String producer,
        Data data) {

    public static final String EVENT_TYPE = "order.created";
    public static final int EVENT_VERSION = 2;
    /** Routing key = event type + "." + "v" + major version. */
    public static final String ROUTING_KEY = "order.created.v2";

    public record Data(String orderId, String status, String createdAt, List<Item> items, String deliveryOption) {
    }

    public record Item(String sku, int quantity) {
    }

    public static OrderCreatedEventV2 from(UUID eventId, Order order) {
        return new OrderCreatedEventV2(
                eventId.toString(),
                EVENT_TYPE,
                EVENT_VERSION,
                order.updatedAt().toString(),
                "orders",
                new Data(order.id().toString(),
                        order.status().name(),
                        order.createdAt().toString(),
                        order.items().stream().map(i -> new Item(i.sku(), i.quantity())).toList(),
                        order.deliveryOption().name()));
    }
}
