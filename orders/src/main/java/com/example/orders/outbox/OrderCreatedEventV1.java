package com.example.orders.outbox;

import java.util.List;
import java.util.UUID;

import com.example.orders.domain.Order;

/**
 * Wire format of the v1 order creation event. Must stay compatible with
 * contracts/events/order-created.v1.schema.json (checked by OrderCreatedEventV1SchemaTest
 * and by the black-box smoke tests against the payload actually published to RabbitMQ).
 */
public record OrderCreatedEventV1(
        String eventId,
        String eventType,
        int eventVersion,
        String occurredAt,
        String producer,
        Data data) {

    public static final String EVENT_TYPE = "order.created";
    public static final int EVENT_VERSION = 1;
    /** Routing key = event type + "." + "v" + major version. */
    public static final String ROUTING_KEY = "order.created.v1";

    public record Data(String orderId, String status, String createdAt, List<Item> items) {
    }

    public record Item(String sku, int quantity) {
    }

    public static OrderCreatedEventV1 from(UUID eventId, Order order) {
        return new OrderCreatedEventV1(
                eventId.toString(),
                EVENT_TYPE,
                EVENT_VERSION,
                order.updatedAt().toString(),
                "orders",
                new Data(order.id().toString(),
                        order.status().name(),
                        order.createdAt().toString(),
                        order.items().stream().map(i -> new Item(i.sku(), i.quantity())).toList()));
    }
}
