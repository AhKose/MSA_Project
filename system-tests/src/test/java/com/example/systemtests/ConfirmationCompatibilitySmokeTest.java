package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Rolling compatibility of the running Notifications service, driven through the real broker: order.created v1 and v2
 * events for synthetic order IDs are published in a chosen order, exactly as Orders publishes them (same body shape
 * and AMQP metadata). Covers an older producer that sends only v1, both arrival orders and re-deliveries.
 * Publishing to orders.events needs the local development admin broker user (README §8); the smoke observer may not.
 * <p>
 * "Processed" is proven without sleeping: each queue has one consumer, so after a later sentinel event on the same
 * queue has produced its notification, every earlier message on that queue has been handled.
 */
@Tag("smoke")
class ConfirmationCompatibilitySmokeTest {

    private Connection connection;
    private Channel channel;

    @BeforeEach
    void connect() throws Exception {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_ADMIN_USER);
        f.setPassword(Env.RABBIT_ADMIN_PASSWORD);
        connection = f.newConnection("system-tests-confirmation-compatibility");
        channel = connection.createChannel();
        channel.confirmSelect();
    }

    @AfterEach
    void close() throws Exception {
        connection.close();
    }

    /** A synthetic confirmed order with its v1 and v2 confirmation events (different event IDs). */
    private record Order(UUID orderId, UUID v1EventId, UUID v2EventId, String option) {
        static Order create(String option) {
            return new Order(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), option);
        }

        String body(int version) {
            String data = """
                    "orderId":"%s","status":"CONFIRMED","createdAt":"2026-12-15T10:15:30.101234Z",
                    "items":[{"sku":"KB-001","quantity":2},{"sku":"MS-002","quantity":1}]""".formatted(orderId);
            if (version == 2) {
                data += ",\"deliveryOption\":\"" + option + "\"";
            }
            return """
                    {"eventId":"%s","eventType":"order.created","eventVersion":%d,
                     "occurredAt":"2026-12-15T10:15:30.121234Z","producer":"orders","data":{%s}}"""
                    .formatted(version == 1 ? v1EventId : v2EventId, version, data);
        }
    }

    private void publish(Order o, int version) throws Exception {
        String key = "order.created.v" + version;
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                .contentType("application/json")
                .contentEncoding("UTF-8")
                .deliveryMode(2)
                .messageId((version == 1 ? o.v1EventId() : o.v2EventId()).toString())
                .type(key)
                .appId("orders")
                .headers(Map.of("event-type", "order.created", "event-version", version))
                .build();
        channel.basicPublish("orders.events", key, props, o.body(version).getBytes(StandardCharsets.UTF_8));
        channel.waitForConfirmsOrDie(5_000);
    }

    /** Publishes a sentinel on the given version's queue and waits until it was processed. */
    private void drain(int version) throws Exception {
        Order sentinel = Order.create("STANDARD");
        publish(sentinel, version);
        Api.awaitNotification(sentinel.orderId(), version == 2); // v1-only sentinel has no delivery option
    }

    private static List<JsonNode> confirmations(UUID orderId) {
        return Api.notificationsFor(orderId, "ORDER_CONFIRMED");
    }

    private static JsonNode onlyNotification(UUID orderId) {
        JsonNode all = Api.notificationsFor(orderId);
        assertThat(all).as("notifications of order %s", orderId).hasSize(1);
        assertThat(all.get(0).get("type").asText()).isEqualTo("ORDER_CONFIRMED");
        return all.get(0);
    }

    @Test
    @DisplayName("older producer, v1 only: one confirmation without delivery option; a v1 re-delivery adds nothing")
    void v1Only() throws Exception {
        Order o = Order.create("EXPRESS");

        publish(o, 1);
        JsonNode n = Api.awaitNotification(o.orderId(), false);
        publish(o, 1);
        drain(1);

        assertThat(onlyNotification(o.orderId())).isEqualTo(n);
        assertThat(n.get("deliveryOption").isNull()).isTrue();
        assertThat(n.get("eventId").asText()).isEqualTo(o.v1EventId().toString());
        assertThat(n.get("message").asText()).isEqualTo("Order " + o.orderId() + " confirmed: 2 item(s), 3 unit(s) reserved.");
    }

    @Test
    @DisplayName("v1 first: the confirmation is created, then v2 enriches that same record; re-deliveries keep it")
    void v1ThenV2() throws Exception {
        Order o = Order.create("EXPRESS");

        publish(o, 1);
        JsonNode plain = Api.awaitNotification(o.orderId(), false);
        publish(o, 2);
        JsonNode enriched = Api.awaitNotification(o.orderId(), true);

        assertThat(enriched.get("id")).as("same notification identity").isEqualTo(plain.get("id"));
        assertThat(enriched.get("eventId")).isEqualTo(plain.get("eventId"));
        assertThat(enriched.get("createdAt")).isEqualTo(plain.get("createdAt"));
        assertThat(enriched.get("deliveryOption").asText()).isEqualTo("EXPRESS");
        assertThat(enriched.get("message").asText()).isEqualTo(
                "Order " + o.orderId() + " confirmed: 2 item(s), 3 unit(s) reserved. Delivery: Express.");

        publish(o, 2); // v2 re-delivery
        publish(o, 1); // v1 re-delivery
        drain(2);
        drain(1);
        assertThat(onlyNotification(o.orderId())).isEqualTo(enriched);
    }

    @Test
    @DisplayName("v2 first: the enriched confirmation is created, a later v1 keeps its delivery option; re-deliveries keep it")
    void v2ThenV1() throws Exception {
        Order o = Order.create("STANDARD");

        publish(o, 2);
        JsonNode enriched = Api.awaitNotification(o.orderId(), true);
        assertThat(enriched.get("eventId").asText()).isEqualTo(o.v2EventId().toString());
        assertThat(enriched.get("deliveryOption").asText()).isEqualTo("STANDARD");
        assertThat(enriched.get("message").asText()).endsWith("Delivery: Standard.");

        publish(o, 1);
        drain(1);
        assertThat(onlyNotification(o.orderId())).as("after the late v1").isEqualTo(enriched);

        publish(o, 2); // v2 re-delivery
        drain(2);
        assertThat(onlyNotification(o.orderId())).as("after a v2 re-delivery").isEqualTo(enriched);
        assertThat(confirmations(o.orderId())).hasSize(1);
    }
}
