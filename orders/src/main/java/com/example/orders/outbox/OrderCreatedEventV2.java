package com.example.orders.outbox;

import java.util.List;
import java.util.UUID;

import com.example.orders.domain.DeliveryOption;
import com.example.orders.domain.Order;

/** Wire format of contracts/events/order-created.v2.schema.json. */
public record OrderCreatedEventV2(String eventId, String eventType, int eventVersion, String occurredAt,
                                  String producer, Data data) {

    public static final String EVENT_TYPE = "order.created";
    public static final int EVENT_VERSION = 2;
    public static final String ROUTING_KEY = "order.created.v2";

    public record Data(String orderId, String status, String createdAt, List<OrderCreatedEventV1.Item> items,
                       DeliveryOption deliveryOption) {
    }

    public static OrderCreatedEventV2 from(UUID eventId, Order order) {
        var items = order.items().stream().map(i -> new OrderCreatedEventV1.Item(i.sku(), i.quantity())).toList();
        return new OrderCreatedEventV2(eventId.toString(), EVENT_TYPE, EVENT_VERSION, order.updatedAt().toString(),
                "orders", new Data(order.id().toString(), order.status().name(), order.createdAt().toString(), items,
                        order.deliveryOption()));
    }
}
