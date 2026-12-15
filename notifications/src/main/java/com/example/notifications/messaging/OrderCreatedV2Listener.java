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
 * notifications.order-created.v2. Orders publishes v1 and v2 for every confirmed order; the two arrive on separate
 * queues in any order (or v2 not at all from an older producer). Both lead to the same single ORDER_CONFIRMED
 * notification per order:
 * <ul>
 *   <li>v1 first ({@link OrderCreatedListener}, unchanged): normal confirmation; v2 then enriches that same record with
 *       the delivery option and a message naming it;</li>
 *   <li>v2 first: the record is created enriched; v1 later finds it and changes nothing;</li>
 *   <li>v2 redelivered: the same values are written again, the single record stays as it is.</li>
 * </ul>
 * Messages that cannot be understood are rejected without requeue and dead-lettered to
 * notifications.order-created.v2.dlq.
 */
@Component
public class OrderCreatedV2Listener {

    private static final Logger log = LoggerFactory.getLogger(OrderCreatedV2Listener.class);
    private static final Map<String, String> LABELS = Map.of("STANDARD", "Standard", "EXPRESS", "Express");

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

    /** Human-readable delivery option, as shown in the notification message. */
    public static String label(String deliveryOption) {
        return deliveryOption == null ? null : LABELS.get(deliveryOption);
    }

    @RabbitListener(queues = "${notifications.order-created-v2-queue}")
    public void onOrderCreated(Message message) {
        OrderCreatedV2 event;
        try {
            event = json.readValue(new String(message.getBody(), StandardCharsets.UTF_8), OrderCreatedV2.class);
        } catch (JacksonException e) {
            throw new AmqpRejectAndDontRequeueException("Unreadable order.created v2 payload", e);
        }
        if (!"order.created".equals(event.eventType()) || event.eventVersion() == null || event.eventVersion() != 2
                || event.eventId() == null || event.data() == null || event.data().orderId() == null
                || event.occurredAt() == null || label(event.data().deliveryOption()) == null) {
            throw new AmqpRejectAndDontRequeueException("Not a valid order.created v2 event: type=" + event.eventType()
                    + " version=" + event.eventVersion()
                    + " deliveryOption=" + (event.data() == null ? null : event.data().deliveryOption()));
        }

        List<OrderCreatedV2.Item> items = event.data().items() == null ? List.of() : event.data().items();
        int units = items.stream().mapToInt(OrderCreatedV2.Item::quantity).sum();
        // Same text as the v1 confirmation (OrderCreatedListener), plus the delivery option.
        String text = "Order %s confirmed: %d item(s), %d unit(s) reserved. Delivery: %s.".formatted(
                event.data().orderId(), items.size(), units, label(event.data().deliveryOption()));

        boolean created = notifications.upsertConfirmationWithDeliveryOption(new Notification(
                UUID.randomUUID(), event.data().orderId(), event.eventId(), "ORDER_CONFIRMED", "IN_APP", text,
                event.occurredAt(), Instant.now().truncatedTo(ChronoUnit.MICROS), event.data().deliveryOption()));
        log.info("{} confirmation for order {} with {} delivery (v2 eventId={})", created ? "Stored" : "Enriched",
                event.data().orderId(), event.data().deliveryOption(), event.eventId());
    }
}
