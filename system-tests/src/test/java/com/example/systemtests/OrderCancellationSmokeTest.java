package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.StreamSupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("smoke")
class OrderCancellationSmokeTest {

    private static final String EXCHANGE = "orders.events";
    private static final String ROUTING_KEY = "order.cancelled.v1";

    @Test
    void concurrentCancellationReleasesOnlyItsReservationAndPublishesOneEvent() throws Exception {
        Compose.loadDemoData();
        Api.Response other = Api.createOrder(Map.of("KB-001", 3));
        assertThat(other.status()).isEqualTo(201);
        String otherReservationPath = "/api/reservations/" + other.body().path("orderId").asText();
        JsonNode otherReservation = Api.get(otherReservationPath).body();
        Map<String, Api.Stock> before = Api.stock();

        Map<String, Integer> ordered = Map.of("KB-001", 2, "MS-002", 1);
        Api.Response created = Api.createOrder(ordered);
        assertThat(created.status()).isEqualTo(201);
        UUID orderId = UUID.fromString(created.body().path("orderId").asText());
        Api.awaitNotification(orderId);
        String orderPath = "/api/orders/" + orderId;
        String cancelPath = orderPath + "/cancel";

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(Env.RABBIT_HOST);
        factory.setPort(Env.RABBIT_PORT);
        factory.setVirtualHost(Env.RABBIT_VHOST);
        factory.setUsername(Env.RABBIT_USER);
        factory.setPassword(Env.RABBIT_PASSWORD);
        try (var connection = factory.newConnection(); var channel = connection.createChannel();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String queue = "smoke.order-cancelled." + UUID.randomUUID();
            channel.queueDeclare(queue, false, true, true, Map.of());
            channel.queueBind(queue, EXCHANGE, ROUTING_KEY);

            var first = executor.submit(() -> Api.post(cancelPath));
            var second = executor.submit(() -> Api.post(cancelPath));
            var responses = java.util.List.of(first.get(), second.get());
            assertThat(responses).allSatisfy(response -> {
                assertThat(response.status()).isIn(200, 202);
                assertThat(response.body().path("status").asText())
                        .isEqualTo(response.status() == 200 ? "CANCELLED" : "CANCELLATION_PENDING");
            });
            Api.Response cancelled = responses.stream().filter(response -> response.status() == 200)
                    .findFirst().orElseThrow();
            assertThat(Api.post(cancelPath).body()).isEqualTo(cancelled.body());
            assertThat(cancelled.body().path("status").asText()).isEqualTo("CANCELLED");
            assertThat(cancelled.body().path("items")).isEqualTo(created.body().path("items"));
            assertThat(Api.get(orderPath).body()).isEqualTo(cancelled.body());
            assertThat(Api.stock()).isEqualTo(before);
            assertThat(Api.get(otherReservationPath).body()).isEqualTo(otherReservation);
            String reservationPath = "/api/reservations/" + orderId;
            assertThat(Api.get(reservationPath).body().path("status").asText()).isEqualTo("RELEASED");
            assertThat(Api.post(reservationPath + "/release").status()).isEqualTo(403);

            GetResponse delivery = Await.until(ROUTING_KEY, () -> readEvent(channel, queue));
            JsonNode payload = Api.JSON.readTree(delivery.getBody());
            var schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
                    Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.schema.json").toFile()),
                    SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
            assertThat(schema.validate(payload)).isEmpty();
            assertThat(schema.validate(Api.JSON.readTree(
                    Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.example.json").toFile()))).isEmpty();
            assertThat(delivery.getEnvelope().getExchange()).isEqualTo(EXCHANGE);
            assertThat(delivery.getEnvelope().getRoutingKey()).isEqualTo(ROUTING_KEY);
            assertThat(delivery.getProps().getType()).isEqualTo(ROUTING_KEY);
            assertThat(delivery.getProps().getContentType()).isEqualTo("application/json");
            String eventId = payload.path("eventId").asText();
            assertThat(delivery.getProps().getMessageId()).isEqualTo(eventId);
            assertThat(payload.path("occurredAt").asText()).isEqualTo(cancelled.body().path("updatedAt").asText());
            JsonNode data = payload.path("data");
            assertThat(data.path("orderId").asText()).isEqualTo(orderId.toString());
            Map<String, Integer> released = new HashMap<>();
            data.path("items").forEach(i -> released.put(i.path("sku").asText(), i.path("quantity").asInt()));
            assertThat(data.path("items").size()).isEqualTo(ordered.size());
            assertThat(released).isEqualTo(ordered);

            JsonNode notifications = Await.until("both order notifications", () -> {
                JsonNode records = Api.notificationsFor(orderId);
                return records.size() >= 2 ? records : null;
            });
            assertThat(StreamSupport.stream(notifications.spliterator(), false).map(n -> n.path("type").asText()))
                    .containsExactlyInAnyOrder("ORDER_CONFIRMED", "ORDER_CANCELLED");
            assertThat(notifications).anySatisfy(n -> {
                assertThat(n.path("eventId").asText()).isEqualTo(eventId);
                assertThat(n.path("orderId").asText()).isEqualTo(orderId.toString());
                assertThat(n.path("type").asText()).isEqualTo("ORDER_CANCELLED");
            });
            assertThat(Compose.sql("orders_svc", "orders", "SELECT count(*) FROM outbox WHERE aggregate_id = '"
                    + orderId + "' AND routing_key = 'order.cancelled.v1'")).isEqualTo("1");
        }
    }

    @Test
    void unknownAndRejectedOrdersCannotBeCancelled() {
        assertThat(Api.post("/api/orders/" + UUID.randomUUID() + "/cancel").status()).isEqualTo(404);
        Api.Response rejected = Api.createOrder(Map.of("NO-SUCH-SKU", 1));
        assertThat(rejected.status()).isEqualTo(422);
        String orderPath = "/api/orders/" + rejected.body().path("orderId").asText();
        assertThat(Api.post(orderPath + "/cancel").status()).isEqualTo(409);
        assertThat(Api.get(orderPath).body().path("status").asText()).isEqualTo("REJECTED");
    }

    private static GetResponse readEvent(Channel channel, String queue) {
        try {
            return channel.basicGet(queue, true);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
