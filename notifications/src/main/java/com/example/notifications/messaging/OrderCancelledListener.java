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
 * Consumes order.cancelled.v1 (contracts/events/order-cancelled.v1.schema.json) from the queue
 * notifications.order-cancelled.v1 and stores one ORDER_CANCELLED notification per order.
 * Re-deliveries of the same event ID are ignored (unique event_id), and a second cancellation notification for the
 * same order is never stored (unique partial index). Messages that cannot be understood are rejected without
 * requeue and dead-lettered to notifications.order-cancelled.v1.dlq.
 */
@Component
public class OrderCancelledListener {

    static final String TYPE = "ORDER_CANCELLED";

    private static final Logger log = LoggerFactory.getLogger(OrderCancelledListener.class);

    private final NotificationRepository notifications;
    private final JsonMapper json;

    public OrderCancelledListener(NotificationRepository notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderCancelledV1(UUID eventId, String eventType, Integer eventVersion, Instant occurredAt, Data data) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Data(UUID orderId, String status, List<Item> items) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Item(String sku, int quantity) {
        }
    }

    @RabbitListener(queues = "${notifications.order-cancelled-queue}")
    public void onOrderCancelled(Message message) {
        OrderCancelledV1 event;
        try {
            event = json.readValue(new String(message.getBody(), StandardCharsets.UTF_8), OrderCancelledV1.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.cancelled payload", e);
        }
        if (!"order.cancelled".equals(event.eventType()) || event.eventVersion() == null || event.eventVersion() != 1
                || event.eventId() == null || event.data() == null || event.data().orderId() == null
                || event.occurredAt() == null) {
            throw new AmqpRejectAndDontRequeueException(
                    "Not a valid order.cancelled v1 event: type=" + event.eventType() + " version=" + event.eventVersion());
        }

        List<OrderCancelledV1.Item> items = event.data().items() == null ? List.of() : event.data().items();
        int units = items.stream().mapToInt(OrderCancelledV1.Item::quantity).sum();
        String text = "Order %s cancelled: %d item(s), %d unit(s) released.".formatted(
                event.data().orderId(), items.size(), units);

        boolean inserted = notifications.insertIfAbsent(new Notification(
                UUID.randomUUID(), event.data().orderId(), event.eventId(), TYPE, "IN_APP", text,
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS)));
        if (inserted) {
            log.info("Stored cancellation notification for order {} (eventId={})", event.data().orderId(),
                    event.eventId());
        } else {
            log.info("Ignored duplicate cancellation eventId={} for order {}", event.eventId(), event.data().orderId());
        }
    }
}
