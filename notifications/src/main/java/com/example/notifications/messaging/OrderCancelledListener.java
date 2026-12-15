package com.example.notifications.messaging;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;

@Component
public class OrderCancelledListener {

    private final NotificationRepository notifications;
    private final JsonMapper json;

    public OrderCancelledListener(NotificationRepository notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderCancelledV1(UUID eventId, String eventType, Integer eventVersion, Instant occurredAt, Data data) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Data(UUID orderId, String status) {
        }
    }

    @RabbitListener(queues = "${notifications.order-cancelled-queue}")
    public void onOrderCancelled(Message message) {
        OrderCancelledV1 event;
        try {
            event = json.readValue(message.getBody(), OrderCancelledV1.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.cancelled payload", e);
        }
        if (event == null || !"order.cancelled".equals(event.eventType()) || !Integer.valueOf(1).equals(event.eventVersion())
                || event.eventId() == null || event.occurredAt() == null || event.data() == null
                || event.data().orderId() == null || !"CANCELLED".equals(event.data().status())) {
            throw new AmqpRejectAndDontRequeueException("Not a valid order.cancelled v1 event");
        }

        UUID orderId = event.data().orderId();
        notifications.insertIfAbsent(new Notification(UUID.randomUUID(), orderId, event.eventId(),
                "ORDER_CANCELLED", "IN_APP", "Order %s cancelled. Its stock has been released.".formatted(orderId),
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS), null));
    }
}
