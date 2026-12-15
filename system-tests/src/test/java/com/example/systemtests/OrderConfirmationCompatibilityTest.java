package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("smoke")
class OrderConfirmationCompatibilityTest {

    @Test
    void v1AloneCreatesConfirmationAndV2EnrichesTheSameRecord() throws Exception {
        UUID order = UUID.randomUUID();
        try (var connection = connect(); var channel = connection.createChannel()) {
            UUID firstEvent = UUID.randomUUID();
            publish(channel, order, firstEvent, 1, null);
            JsonNode before = awaitConfirmation(order, null);
            assertThat(before.path("eventId").asText()).isEqualTo(firstEvent.toString());

            UUID v2Event = UUID.randomUUID();
            publish(channel, order, v2Event, 2, "EXPRESS");
            JsonNode enriched = awaitConfirmation(order, "EXPRESS");
            assertThat(enriched.path("message").asText()).contains("Express");
            for (String field : new String[]{"id", "eventId", "createdAt", "eventOccurredAt"}) {
                assertThat(enriched.get(field)).isEqualTo(before.get(field));
            }
            publish(channel, order, v2Event, 2, "EXPRESS");
            awaitQueueProgress(channel, 2);
            assertThat(Api.notificationsFor(order)).containsExactly(enriched);
        }
    }

    @Test
    void laterV1AndV2RedeliveryPreserveV2FirstConfirmation() throws Exception {
        UUID order = UUID.randomUUID();
        try (var connection = connect(); var channel = connection.createChannel()) {
            UUID v2Event = UUID.randomUUID();
            publish(channel, order, v2Event, 2, "STANDARD");
            JsonNode enriched = awaitConfirmation(order, "STANDARD");
            assertThat(enriched.path("eventId").asText()).isEqualTo(v2Event.toString());
            assertThat(enriched.path("message").asText()).contains("Standard");

            publish(channel, order, UUID.randomUUID(), 1, null);
            publish(channel, order, v2Event, 2, "STANDARD");
            awaitQueueProgress(channel, 1);
            awaitQueueProgress(channel, 2);
            assertThat(Api.notificationsFor(order)).containsExactly(enriched);
        }
    }

    @Test
    void bothQueuesCanProcessTheSameOrderTogether() throws Exception {
        UUID order = UUID.randomUUID();
        try (var connection = connect(); var channel = connection.createChannel()) {
            UUID v1Event = UUID.randomUUID();
            UUID v2Event = UUID.randomUUID();
            publish(channel, order, v1Event, 1, null);
            publish(channel, order, v2Event, 2, "EXPRESS");
            awaitQueueProgress(channel, 1);
            awaitQueueProgress(channel, 2);
            JsonNode enriched = awaitConfirmation(order, "EXPRESS");
            assertThat(enriched.path("eventId").asText()).isIn(v1Event.toString(), v2Event.toString());
            assertThat(Api.notificationsFor(order)).containsExactly(enriched);
        }
    }

    private static Connection connect() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(Env.RABBIT_HOST);
        factory.setPort(Env.RABBIT_PORT);
        factory.setVirtualHost(Env.RABBIT_VHOST);
        factory.setUsername(System.getProperty("rabbitmq.publisher.user", "orders_svc"));
        factory.setPassword(System.getProperty("rabbitmq.publisher.password", "orders_rabbit_pw"));
        return factory.newConnection();
    }

    private static void publish(Channel channel, UUID orderId, UUID eventId, int version, String option) throws Exception {
        String time = Instant.now().toString();
        var payload = Api.JSON.createObjectNode();
        payload.put("eventId", eventId.toString()).put("eventType", "order.created").put("eventVersion", version)
                .put("occurredAt", time).put("producer", "orders");
        var data = payload.putObject("data").put("orderId", orderId.toString()).put("status", "CONFIRMED")
                .put("createdAt", time);
        data.putArray("items").addObject().put("sku", "KB-001").put("quantity", 1);
        if (option != null) {
            data.put("deliveryOption", option);
        }

        String key = "order.created.v" + version;
        var properties = new AMQP.BasicProperties.Builder().type(key).contentType("application/json")
                .messageId(eventId.toString()).headers(Map.of("event-type", "order.created", "event-version", version))
                .build();
        channel.basicPublish("orders.events", key, properties, Api.JSON.writeValueAsBytes(payload));
    }

    private static void awaitQueueProgress(Channel channel, int version) throws Exception {
        UUID sentinel = UUID.randomUUID();
        String option = version == 2 ? "STANDARD" : null;
        publish(channel, sentinel, UUID.randomUUID(), version, option);
        awaitConfirmation(sentinel, option);
    }

    private static JsonNode awaitConfirmation(UUID order, String option) {
        return Await.until("confirmation for " + order + " with option " + option, () -> {
            JsonNode notifications = Api.notificationsFor(order);
            if (notifications.isEmpty()) {
                return null;
            }
            assertThat(notifications).hasSize(1);
            JsonNode confirmation = notifications.get(0);
            assertThat(confirmation.path("type").asText()).isEqualTo("ORDER_CONFIRMED");
            return java.util.Objects.equals(confirmation.path("deliveryOption").asText(null), option)
                    ? confirmation : null;
        });
    }
}
