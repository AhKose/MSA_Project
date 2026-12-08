package com.example.notifications.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;

/**
 * Consumes order.created.v1 (contracts/events/order-created.v1.schema.json) from the queue
 * notifications.order-created.v1 and stores one ORDER_CONFIRMED notification per event.
 * Duplicate deliveries are ignored (unique event_id). Messages that cannot be understood are
 * rejected without requeue and dead-lettered to notifications.order-created.v1.dlq.
 */
@Component
public class OrderCreatedListener {

    private static final Logger log = LoggerFactory.getLogger(OrderCreatedListener.class);

    private final NotificationRepository notifications;
    private final JsonMapper json;

    public OrderCreatedListener(NotificationRepository notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderCreatedV1(UUID eventId, String eventType, Integer eventVersion, Instant occurredAt, Data data) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Data(UUID orderId, String status, List<Item> items) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Item(String sku, int quantity) {
        }
    }

    @RabbitListener(queues = "${notifications.order-created-queue}")
    public void onOrderCreated(Message message) {
        OrderCreatedV1 event;
        try {
            event = json.readValue(new String(message.getBody(), StandardCharsets.UTF_8), OrderCreatedV1.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.created payload", e);
        }
        if (!"order.created".equals(event.eventType()) || event.eventVersion() == null || event.eventVersion() != 1
                || event.eventId() == null || event.data() == null || event.data().orderId() == null
                || event.occurredAt() == null) {
            throw new AmqpRejectAndDontRequeueException(
                    "Not a valid order.created v1 event: type=" + event.eventType() + " version=" + event.eventVersion());
        }

        List<OrderCreatedV1.Item> items = event.data().items() == null ? List.of() : event.data().items();
        int units = items.stream().mapToInt(OrderCreatedV1.Item::quantity).sum();
        String text = "Order %s confirmed: %d item(s), %d unit(s) reserved.".formatted(
                event.data().orderId(), items.size(), units);

        boolean inserted = notifications.insertIfAbsent(new Notification(
                UUID.randomUUID(), event.data().orderId(), event.eventId(), "ORDER_CONFIRMED", "IN_APP", text,
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS)));
        if (inserted) {
            log.info("Stored notification for order {} (eventId={})", event.data().orderId(), event.eventId());
        } else {
            log.info("Ignored duplicate eventId={}", event.eventId());
        }
    }
}
