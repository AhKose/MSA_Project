package com.example.orders.outbox;

import java.util.List;
import java.util.UUID;

import com.example.orders.domain.Order;

/** Wire format of contracts/events/order-cancelled.v1.schema.json. */
public record OrderCancelledEventV1(UUID eventId, String eventType, int eventVersion, String occurredAt,
                                    String producer, Data data) {

    public static final String EVENT_TYPE = "order.cancelled";
    public static final int EVENT_VERSION = 1;
    public static final String ROUTING_KEY = "order.cancelled.v1";

    public record Data(UUID orderId, String status, List<Item> items) {
    }

    public record Item(String sku, int quantity) {
    }

    public static OrderCancelledEventV1 from(UUID eventId, Order order) {
        return new OrderCancelledEventV1(eventId, EVENT_TYPE, EVENT_VERSION, order.updatedAt().toString(), "orders",
                new Data(order.id(), order.status().name(),
                        order.items().stream().map(line -> new Item(line.sku(), line.quantity())).toList()));
    }
}
