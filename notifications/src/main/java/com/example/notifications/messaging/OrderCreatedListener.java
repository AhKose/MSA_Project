package com.example.notifications.messaging;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.example.notifications.domain.Notification;
import com.example.notifications.domain.NotificationRepository;

/**
 * Consumes either version of order.created and stores one confirmation per order.
 * A v2 delivery enriches a confirmation created by v1.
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
    record OrderCreated(UUID eventId, String eventType, Integer eventVersion, Instant occurredAt, Data data) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Data(UUID orderId, List<Item> items, JsonNode deliveryOption) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Item(String sku, int quantity) {
        }
    }

    @RabbitListener(queues = "${notifications.order-created-queue}")
    @RabbitListener(queues = "${notifications.order-created-v2-queue}")
    public void onOrderCreated(Message message) {
        OrderCreated event;
        try {
            event = json.readValue(message.getBody(), OrderCreated.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.created payload", e);
        }
        if (event == null || !"order.created".equals(event.eventType()) || event.eventVersion() == null
                || (event.eventVersion() != 1 && event.eventVersion() != 2)
                || event.eventId() == null || event.data() == null || event.data().orderId() == null
                || event.occurredAt() == null) {
            throw new AmqpRejectAndDontRequeueException("Invalid order.created event");
        }

        List<OrderCreated.Item> items = event.data().items() == null ? List.of() : event.data().items();
        int units = items.stream().mapToInt(OrderCreated.Item::quantity).sum();
        String text = "Order %s confirmed: %d item(s), %d unit(s) reserved.".formatted(
                event.data().orderId(), items.size(), units);

        String deliveryOption = null;
        if (event.eventVersion() == 2) {
            JsonNode option = event.data().deliveryOption();
            if (option == null || !option.isTextual()) {
                throw new AmqpRejectAndDontRequeueException("Missing order.created v2 delivery option");
            }
            deliveryOption = option.stringValue();
            String label = switch (deliveryOption) {
                case "STANDARD" -> "Standard";
                case "EXPRESS" -> "Express";
                default -> throw new AmqpRejectAndDontRequeueException("Invalid order.created v2 delivery option");
            };
            text += " Delivery option: " + label + ".";
        }

        boolean saved = notifications.saveConfirmation(new Notification(
                UUID.randomUUID(), event.data().orderId(), event.eventId(), "ORDER_CONFIRMED", "IN_APP", text,
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS), deliveryOption));
        if (saved) {
            log.info("Stored or enriched confirmation for order {} (eventId={})", event.data().orderId(), event.eventId());
        } else {
            log.info("Confirmation already up to date for order {} (eventId={})", event.data().orderId(), event.eventId());
        }
    }
}
