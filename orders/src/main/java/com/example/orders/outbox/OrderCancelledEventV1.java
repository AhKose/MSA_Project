package com.example.orders.outbox;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.orders.domain.Order;

/**
 * Wire format of the v1 full-cancellation event. Must stay identical to the closed schema
 * contracts/events/order-cancelled.v1.schema.json (checked by OrderCancelledEventV1SchemaTest and by the
 * black-box contract test against the payload actually published to RabbitMQ).
 */
public record OrderCancelledEventV1(
        String eventId,
        String eventType,
        int eventVersion,
        String occurredAt,
        String producer,
        Data data) {

    public static final String EVENT_TYPE = "order.cancelled";
    public static final int EVENT_VERSION = 1;
    /** Routing key = event type + "." + "v" + major version. */
    public static final String ROUTING_KEY = "order.cancelled.v1";

    public record Data(String orderId, String status, List<Item> items) {
    }

    public record Item(String sku, int quantity) {
    }

    /**
     * @param cancelledAt   when the order became CANCELLED
     * @param releasedLines the lines Inventory released, i.e. the exact quantities returned to stock
     */
    public static OrderCancelledEventV1 from(UUID eventId, UUID orderId, Instant cancelledAt,
                                             List<Order.OrderLine> releasedLines) {
        return new OrderCancelledEventV1(
                eventId.toString(),
                EVENT_TYPE,
                EVENT_VERSION,
                cancelledAt.toString(),
                "orders",
                new Data(orderId.toString(), "CANCELLED",
                        releasedLines.stream().map(l -> new Item(l.sku(), l.quantity())).toList()));
    }
}
