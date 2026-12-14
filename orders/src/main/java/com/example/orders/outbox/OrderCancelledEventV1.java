package com.example.orders.outbox;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.orders.domain.Order;

/** Wire format of contracts/events/order-cancelled.v1.schema.json. */
public record OrderCancelledEventV1(String eventId, String eventType, int eventVersion, String occurredAt,
                                    String producer, Data data) {

    public static final String EVENT_TYPE = "order.cancelled";
    public static final int EVENT_VERSION = 1;
    public static final String ROUTING_KEY = "order.cancelled.v1";

    public record Data(String orderId, String status, List<Item> items) {
    }

    public record Item(String sku, int quantity) {
    }

    public static OrderCancelledEventV1 from(UUID eventId, UUID orderId, Instant cancelledAt,
                                             List<Order.OrderLine> releasedItems) {
        return new OrderCancelledEventV1(eventId.toString(), EVENT_TYPE, EVENT_VERSION, cancelledAt.toString(), "orders",
                new Data(orderId.toString(), "CANCELLED",
                        releasedItems.stream().map(i -> new Item(i.sku(), i.quantity())).toList()));
    }
}
