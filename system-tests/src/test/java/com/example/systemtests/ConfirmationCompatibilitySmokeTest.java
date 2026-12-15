package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("smoke")
class ConfirmationCompatibilitySmokeTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void preservesConfirmationIdentityInEitherArrivalOrder(int firstVersion) throws Exception {
        UUID orderId = UUID.randomUUID();
        ObjectNode v1 = event(1, orderId, "EXPRESS");
        ObjectNode v2 = event(2, orderId, "EXPRESS");
        try (var connection = publisher().newConnection(); var channel = connection.createChannel()) {
            ObjectNode first = firstVersion == 1 ? v1 : v2;
            publish(channel, first);
            JsonNode original = Api.awaitNotification(orderId);
            assertThat(original.path("eventId")).isEqualTo(first.path("eventId"));
            assertThat(original.has("deliveryOption")).isEqualTo(firstVersion == 2);

            publish(channel, firstVersion == 1 ? v2 : v1);
            publish(channel, v2);
            publish(channel, v2);
            awaitQueueProgress(channel);

            JsonNode enriched = assertSingleConfirmation(orderId, "EXPRESS", "Express");
            for (String field : new String[] {"id", "eventId", "createdAt", "eventOccurredAt"}) {
                assertThat(enriched.path(field)).as(field).isEqualTo(original.path(field));
            }
            assertThat(Api.get("/api/notifications/" + original.path("id").asText()).body()).isEqualTo(enriched);
        }
    }

    @Test
    void independentlyConsumedQueuesConvergeOnOneEnrichedConfirmation() throws Exception {
        UUID orderId = UUID.randomUUID();
        ObjectNode v1 = event(1, orderId, "STANDARD");
        ObjectNode v2 = event(2, orderId, "STANDARD");
        try (var connection = publisher().newConnection(); var channel = connection.createChannel()) {
            publish(channel, v1);
            publish(channel, v2);
            publish(channel, v1);
            publish(channel, v2);
            awaitQueueProgress(channel);
            assertSingleConfirmation(orderId, "STANDARD", "Standard");
        }
    }

    private static JsonNode assertSingleConfirmation(UUID orderId, String option, String label) {
        JsonNode notifications = Api.notificationsFor(orderId);
        assertThat(notifications).hasSize(1);
        JsonNode confirmation = notifications.get(0);
        assertThat(confirmation.path("type").asText()).isEqualTo("ORDER_CONFIRMED");
        assertThat(confirmation.path("deliveryOption").asText()).isEqualTo(option);
        assertThat(confirmation.path("message").asText()).contains("Delivery option: " + label);
        return confirmation;
    }

    /** Each listener consumes its queue in order. Sentinels show both queues processed earlier deliveries. */
    private static void awaitQueueProgress(Channel channel) throws IOException {
        UUID v1Sentinel = UUID.randomUUID();
        UUID v2Sentinel = UUID.randomUUID();
        publish(channel, event(1, v1Sentinel, "STANDARD"));
        publish(channel, event(2, v2Sentinel, "STANDARD"));
        Api.awaitNotification(v1Sentinel);
        Api.awaitNotification(v2Sentinel);
    }

    private static ObjectNode event(int version, UUID orderId, String option) throws IOException {
        var template = Env.CONTRACTS_DIR.resolve("events/order-created.v" + version + ".example.json");
        ObjectNode payload = (ObjectNode) Api.JSON.readTree(template.toFile());
        payload.put("eventId", UUID.randomUUID().toString());
        ObjectNode data = (ObjectNode) payload.path("data");
        data.put("orderId", orderId.toString());
        if (version == 2) data.put("deliveryOption", option);
        return payload;
    }

    private static void publish(Channel channel, ObjectNode event) throws IOException {
        int version = event.path("eventVersion").asInt();
        String routingKey = "order.created.v" + version;
        var properties = new AMQP.BasicProperties.Builder().type(routingKey).contentType("application/json")
                .messageId(event.path("eventId").asText())
                .headers(Map.of("event-type", "order.created", "event-version", version)).build();
        channel.basicPublish("orders.events", routingKey, properties, Api.JSON.writeValueAsBytes(event));
    }

    private static ConnectionFactory publisher() {
        var factory = new ConnectionFactory();
        factory.setHost(Env.RABBIT_HOST);
        factory.setPort(Env.RABBIT_PORT);
        factory.setVirtualHost(Env.RABBIT_VHOST);
        factory.setUsername(System.getProperty("rabbitmq.publisher.user", "orders_svc"));
        factory.setPassword(System.getProperty("rabbitmq.publisher.password", "orders_rabbit_pw"));
        return factory;
    }
}
