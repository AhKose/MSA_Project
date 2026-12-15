package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * Notifications as deployed, fed through the real exchange, bindings and queues with synthetic order.created events in
 * controlled orders: an older producer (v1 only), v1 before v2, v2 before v1, and redeliveries. Publishes as the broker
 * administrator (local dev credentials) because only Orders may write to orders.events; uses random order IDs that
 * belong to no real order.
 */
@Tag("smoke")
class RollingCompatibilitySmokeTest {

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
        connection = f.newConnection("system-tests-rolling-compatibility");
        channel = connection.createChannel();
        channel.confirmSelect();
    }

    @AfterEach
    void close() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    record Confirmation(UUID orderId, UUID v1EventId, UUID v2EventId, String option) {
        static Confirmation of(String option) {
            return new Confirmation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), option);
        }
    }

    private void publish(int version, UUID eventId, UUID orderId, String option) throws Exception {
        String data = """
                "orderId":"%s","status":"CONFIRMED","createdAt":"2026-12-15T10:15:29Z","items":[{"sku":"KB-001","quantity":1}]"""
                .formatted(orderId) + (version == 2 ? ",\"deliveryOption\":\"" + option + "\"" : "");
        String body = """
                {"eventId":"%s","eventType":"order.created","eventVersion":%d,"occurredAt":"2026-12-15T10:15:30Z",\
                "producer":"orders","data":{%s}}""".formatted(eventId, version, data);
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                .contentType("application/json").messageId(eventId.toString()).type("order.created.v" + version)
                .headers(Map.of("event-type", "order.created", "event-version", version)).deliveryMode(2).build();
        channel.basicPublish("orders.events", "order.created.v" + version, true, props, body.getBytes(StandardCharsets.UTF_8));
        channel.waitForConfirmsOrDie(5_000);
    }

    private void v1(Confirmation c) throws Exception {
        publish(1, c.v1EventId(), c.orderId(), null);
    }

    private void v2(Confirmation c) throws Exception {
        publish(2, c.v2EventId(), c.orderId(), c.option());
    }

    /** Sentinel on the given version's queue: once it is processed, everything published before it was processed too. */
    private void drain(int version) throws Exception {
        Confirmation sentinel = Confirmation.of("STANDARD");
        publish(version, version == 1 ? sentinel.v1EventId() : sentinel.v2EventId(), sentinel.orderId(), "STANDARD");
        Api.awaitNotification(sentinel.orderId());
        Await.sleep(Duration.ofMillis(500));
    }

    private static JsonNode single(UUID orderId) {
        var list = Api.notificationsOfType(orderId, "ORDER_CONFIRMED");
        assertThat(list).as("ORDER_CONFIRMED notifications of %s", orderId).hasSize(1);
        return list.get(0);
    }

    @Test
    @DisplayName("older producer, only v1: one normal confirmation without delivery option")
    void onlyV1() throws Exception {
        Confirmation c = Confirmation.of("EXPRESS");
        v1(c);
        JsonNode n = Api.awaitNotification(c.orderId());
        v1(c); // redelivery
        drain(1);
        assertThat(single(c.orderId())).isEqualTo(n);
        assertThat(n.get("deliveryOption").isNull()).isTrue();
        assertThat(n.get("message").asText()).doesNotContain("Delivery");
        assertThat(n.get("eventId").asText()).isEqualTo(c.v1EventId().toString());
    }

    @Test
    @DisplayName("v1 first, then v2 (and v2 redelivered): the same record is enriched once")
    void v1ThenV2() throws Exception {
        Confirmation c = Confirmation.of("EXPRESS");
        v1(c);
        JsonNode plain = Api.awaitNotification(c.orderId());
        v2(c);
        JsonNode enriched = Api.awaitEnrichedConfirmation(c.orderId());

        assertThat(enriched.get("id")).as("same notification identity").isEqualTo(plain.get("id"));
        assertThat(enriched.get("eventId").asText()).isEqualTo(c.v1EventId().toString());
        assertThat(enriched.get("deliveryOption").asText()).isEqualTo("EXPRESS");
        assertThat(enriched.get("message").asText()).endsWith("Delivery: Express.");

        v2(c);
        v1(c);
        drain(2);
        drain(1);
        assertThat(single(c.orderId())).as("after redeliveries").isEqualTo(enriched);
    }

    @Test
    @DisplayName("v2 first, then v1: the delivery option is kept")
    void v2ThenV1() throws Exception {
        Confirmation c = Confirmation.of("STANDARD");
        v2(c);
        JsonNode first = Api.awaitEnrichedConfirmation(c.orderId());
        assertThat(first.get("message").asText()).endsWith("Delivery: Standard.");

        v1(c);
        v2(c);
        drain(1);
        drain(2);
        assertThat(single(c.orderId())).as("after v1 and a v2 redelivery").isEqualTo(first);
    }
}
