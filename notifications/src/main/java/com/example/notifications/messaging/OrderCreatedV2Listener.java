package com.example.notifications.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
 * Consumes order.created.v2 (contracts/events/order-created.v2.schema.json) from the queue
 * notifications.order-created.v2. Orders publishes it next to order.created.v1 for the same order, so this listener
 * does not create a second confirmation: it creates the order's single ORDER_CONFIRMED notification if v1 has not
 * been processed yet, and otherwise enriches the existing one with the delivery option (see
 * {@link NotificationRepository#upsertConfirmationWithDeliveryOption}). A re-delivery writes the same values again.
 * Messages that cannot be understood are rejected without requeue (dead-lettered to
 * notifications.order-created.v2.dlq).
 */
@Component
public class OrderCreatedV2Listener {

    private static final Logger log = LoggerFactory.getLogger(OrderCreatedV2Listener.class);

    /** Human-readable delivery options, as shown in the notification message. */
    static final Map<String, String> DELIVERY_LABELS = Map.of("STANDARD", "Standard", "EXPRESS", "Express");

    private final NotificationRepository notifications;
    private final JsonMapper json;

    public OrderCreatedV2Listener(NotificationRepository notifications, JsonMapper json) {
        this.notifications = notifications;
        this.json = json;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OrderCreatedV2(UUID eventId, String eventType, Integer eventVersion, Instant occurredAt, Data data) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Data(UUID orderId, String status, List<Item> items, String deliveryOption) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Item(String sku, int quantity) {
        }
    }

    @RabbitListener(queues = "${notifications.order-created-v2-queue}")
    public void onOrderCreatedV2(Message message) {
        OrderCreatedV2 event;
        try {
            event = json.readValue(new String(message.getBody(), StandardCharsets.UTF_8), OrderCreatedV2.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.created v2 payload", e);
        }
        if (!"order.created".equals(event.eventType()) || event.eventVersion() == null || event.eventVersion() != 2
                || event.eventId() == null || event.data() == null || event.data().orderId() == null
                || event.occurredAt() == null || event.data().deliveryOption() == null
                || !DELIVERY_LABELS.containsKey(event.data().deliveryOption())) {
            throw new AmqpRejectAndDontRequeueException("Not a valid order.created v2 event: type="
                    + event.eventType() + " version=" + event.eventVersion()
                    + " deliveryOption=" + (event.data() == null ? null : event.data().deliveryOption()));
        }

        List<OrderCreatedV2.Item> items = event.data().items() == null ? List.of() : event.data().items();
        int units = items.stream().mapToInt(OrderCreatedV2.Item::quantity).sum();
        String option = event.data().deliveryOption();
        // Same wording as the v1 confirmation, plus the delivery option.
        String text = "Order %s confirmed: %d item(s), %d unit(s) reserved. Delivery: %s.".formatted(
                event.data().orderId(), items.size(), units, DELIVERY_LABELS.get(option));

        var outcome = notifications.upsertConfirmationWithDeliveryOption(new Notification(
                UUID.randomUUID(), event.data().orderId(), event.eventId(), "ORDER_CONFIRMED", "IN_APP", text,
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS), option));
        log.info("Confirmation for order {}: {} with {} delivery (v2 eventId={})", event.data().orderId(), outcome,
                option, event.eventId());
    }
}
