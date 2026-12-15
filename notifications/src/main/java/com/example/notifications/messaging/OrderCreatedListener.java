package com.example.notifications.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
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

/** Consumes both confirmation versions and stores one notification per order. */
@Component
public class OrderCreatedListener {

    private final NotificationRepository notifications;
    private final JsonMapper json;

    public OrderCreatedListener(NotificationRepository notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderCreated(UUID eventId, String eventType, Integer eventVersion, Instant occurredAt, Data data) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Data(UUID orderId, List<Item> items, String deliveryOption) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Item(String sku, int quantity) {
        }
    }

    @RabbitListener(queues = "${notifications.order-created-queue}")
    public void onOrderCreated(Message message) {
        consume(message, 1);
    }

    @RabbitListener(queues = "${notifications.order-created-v2-queue}")
    public void onOrderCreatedV2(Message message) {
        consume(message, 2);
    }

    private void consume(Message message, int version) {
        OrderCreated event;
        try {
            event = json.readValue(new String(message.getBody(), StandardCharsets.UTF_8), OrderCreated.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.created payload", e);
        }
        if (event == null || !"order.created".equals(event.eventType()) || !Integer.valueOf(version).equals(event.eventVersion())
                || event.eventId() == null || event.data() == null || event.data().orderId() == null
                || event.occurredAt() == null) {
            throw new AmqpRejectAndDontRequeueException("Not a valid order.created v" + version + " event");
        }

        List<OrderCreated.Item> items = event.data().items() == null ? List.of() : event.data().items();
        int units = items.stream().mapToInt(OrderCreated.Item::quantity).sum();
        String text = "Order %s confirmed: %d item(s), %d unit(s) reserved.".formatted(
                event.data().orderId(), items.size(), units);

        String option = null;
        if (version == 2) {
            option = event.data().deliveryOption();
            String label = switch (option) {
                case "STANDARD" -> "Standard";
                case "EXPRESS" -> "Express";
                case null, default -> throw new AmqpRejectAndDontRequeueException("Invalid v2 delivery option");
            };
            text += " Delivery option: " + label + ".";
        }

        notifications.storeConfirmation(new Notification(
                UUID.randomUUID(), event.data().orderId(), event.eventId(), "ORDER_CONFIRMED", "IN_APP", text,
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS), option));
    }
}
