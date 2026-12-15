package com.example.orders.outbox;

import java.util.List;
import java.util.UUID;

import com.example.orders.domain.DeliveryOption;

/** Wire format of contracts/events/order-created.v2.schema.json. */
public record OrderCreatedEventV2(String eventId, String eventType, int eventVersion, String occurredAt,
                                  String producer, Data data) {

    public static final String EVENT_TYPE = OrderCreatedEventV1.EVENT_TYPE;
    public static final int EVENT_VERSION = 2;
    public static final String ROUTING_KEY = "order.created.v2";

    public record Data(String orderId, String status, String createdAt, List<OrderCreatedEventV1.Item> items,
                       DeliveryOption deliveryOption) {
    }

    public static OrderCreatedEventV2 from(UUID eventId, OrderCreatedEventV1 v1, DeliveryOption deliveryOption) {
        OrderCreatedEventV1.Data data = v1.data();
        return new OrderCreatedEventV2(eventId.toString(), EVENT_TYPE, EVENT_VERSION, v1.occurredAt(), v1.producer(),
                new Data(data.orderId(), data.status(), data.createdAt(), data.items(), deliveryOption));
    }
}
