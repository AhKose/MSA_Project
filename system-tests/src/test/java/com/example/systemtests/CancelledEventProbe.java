package com.example.systemtests;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;

/**
 * Observes every order.cancelled.v1 published on orders.events through its own exclusive, auto-delete queue
 * (never the Notifications queue). Open it before the action under test.
 */
final class CancelledEventProbe implements AutoCloseable {

    record Event(JsonNode payload, GetResponse delivery) {
        String orderId() {
            return payload.at("/data/orderId").asText();
        }
    }

    private final Connection connection;
    private final Channel channel;
    private final String queue;
    private final List<Event> received = new ArrayList<>();

    private CancelledEventProbe() throws Exception {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_USER);
        f.setPassword(Env.RABBIT_PASSWORD);
        connection = f.newConnection("system-tests-cancelled-event-probe");
        channel = connection.createChannel();
        queue = "smoke.order-cancelled." + UUID.randomUUID();
        channel.queueDeclare(queue, false, true, true, Map.of());
        channel.queueBind(queue, "orders.events", "order.cancelled.v1");
    }

    static CancelledEventProbe open() {
        try {
            return new CancelledEventProbe();
        } catch (Exception e) {
            throw new AssertionError("Could not bind a test queue to orders.events / order.cancelled.v1: " + e, e);
        }
    }

    /** Everything received so far (drains the queue first). */
    List<Event> received() {
        drain();
        return List.copyOf(received);
    }

    List<Event> eventsFor(UUID orderId) {
        return received().stream().filter(e -> e.orderId().equals(orderId.toString())).toList();
    }

    /**
     * Waits for the event of {@code sentinelOrderId}. Events are relayed from the outbox in commit order, so once a
     * later order's event has arrived, any earlier event (e.g. a duplicate) has arrived too.
     */
    void awaitEventFor(UUID sentinelOrderId) {
        Await.until("order.cancelled.v1 for order " + sentinelOrderId + " on " + queue,
                () -> eventsFor(sentinelOrderId).isEmpty() ? null : Boolean.TRUE);
    }

    private void drain() {
        try {
            GetResponse r;
            while ((r = channel.basicGet(queue, true)) != null) {
                received.add(new Event(Api.JSON.readTree(r.getBody()), r));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static Set<String> schemaViolations(JsonNode payload) {
        try {
            JsonNode schemaNode = Api.JSON.readTree(
                    Files.readString(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.schema.json")));
            SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
            JsonSchema schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaNode, config);
            return schema.validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        try {
            connection.close(); // the exclusive queue goes with it
        } catch (Exception ignored) {
            // already closed
        }
    }
}
