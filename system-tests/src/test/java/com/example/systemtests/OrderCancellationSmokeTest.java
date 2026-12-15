package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Instant;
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

    @Test
    void fullCancellationRestoresStockAndPublishesOneLogicalEvent() throws Exception {
        Compose.loadDemoData();
        assertThat(Api.createOrder(Map.of("KB-001", 1)).status()).isEqualTo(201);
        Map<String, Api.Stock> beforeOrder = Api.stock();
        Api.Response created = Api.checkout(Map.of("KB-001", 2, "MS-002", 1), Api.Contact.unique());
        assertThat(created.status()).isEqualTo(201);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        String path = "/api/orders/" + orderId;
        Api.awaitNotification(orderId);

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(Env.RABBIT_HOST);
        factory.setPort(Env.RABBIT_PORT);
        factory.setVirtualHost(Env.RABBIT_VHOST);
        factory.setUsername(Env.RABBIT_USER);
        factory.setPassword(Env.RABBIT_PASSWORD);
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            String queue = "smoke.order-cancelled." + UUID.randomUUID();
            channel.queueDeclare(queue, false, true, true, Map.of());
            channel.queueBind(queue, "orders.events", "order.cancelled.v1");

            Api.Response cancelled;
            try (var requests = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = requests.submit(() -> Api.post(path + "/cancel"));
                var second = requests.submit(() -> Api.post(path + "/cancel"));
                Api.Response left = first.get();
                Api.Response right = second.get();
                cancelled = left.status() == 200 ? left : right;
                Api.Response concurrent = left.status() == 200 ? right : left;
                assertThat(cancelled.status()).as("healthy response: %s", cancelled.raw()).isEqualTo(200);
                assertThat(concurrent.status()).isIn(200, 202);
                assertThat(concurrent.body().get("status").asText())
                        .isEqualTo(concurrent.status() == 200 ? "CANCELLED" : "CANCELLATION_PENDING");
            }
            assertThat(cancelled.body().get("status").asText()).isEqualTo("CANCELLED");
            assertThat(cancelled.body().get("items")).isEqualTo(created.body().get("items"));
            assertThat(Api.get(path).body()).isEqualTo(cancelled.body());
            assertThat(Api.stock()).isEqualTo(beforeOrder);
            Api.Response repeated = Api.post(path + "/cancel");
            assertThat(repeated.status()).isEqualTo(200);
            assertThat(repeated.body()).isEqualTo(cancelled.body());
            assertThat(Api.stock()).isEqualTo(beforeOrder);
            assertThat(Api.post("/api/reservations/" + orderId + "/release").status()).isEqualTo(403);

            GetResponse delivery = Await.until("cancellation event for " + orderId, () -> readEvent(channel, queue));
            JsonNode event = Api.JSON.readTree(delivery.getBody());
            JsonNode schema = Api.JSON.readTree(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.schema.json").toFile());
            var validator = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schema,
                    SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build());
            assertThat(validator.validate(event)).isEmpty();
            assertThat(delivery.getEnvelope().getExchange()).isEqualTo("orders.events");
            assertThat(delivery.getEnvelope().getRoutingKey()).isEqualTo("order.cancelled.v1");
            assertThat(delivery.getProps().getContentType()).isEqualTo("application/json");
            assertThat(delivery.getProps().getType()).isEqualTo("order.cancelled.v1");
            String eventId = event.get("eventId").asText();
            assertThat(delivery.getProps().getMessageId()).isEqualTo(eventId);
            assertThat(event.path("data").path("orderId").asText()).isEqualTo(orderId.toString());
            assertThat(event.path("data").path("items")).containsExactlyInAnyOrderElementsOf(cancelled.body().get("items"));
            assertThat(Instant.parse(event.get("occurredAt").asText()))
                    .isEqualTo(Instant.parse(cancelled.body().get("updatedAt").asText()));

            JsonNode notifications = Await.until("cancellation notification for " + orderId, () -> {
                JsonNode list = Api.notificationsFor(orderId);
                return list.size() >= 2 ? list : null;
            });
            assertThat(notifications).extracting(n -> n.path("type").asText())
                    .containsExactlyInAnyOrder("ORDER_CONFIRMED", "ORDER_CANCELLED");
            JsonNode notice = StreamSupport.stream(notifications.spliterator(), false)
                    .filter(n -> "ORDER_CANCELLED".equals(n.path("type").asText())).findFirst().orElseThrow();
            assertThat(notice.get("orderId").asText()).isEqualTo(orderId.toString());
            assertThat(notice.get("eventId").asText()).isEqualTo(eventId);
            assertThat(Compose.sql("orders_svc", "orders", """
                    SELECT event_id FROM outbox WHERE aggregate_id = '%s' AND routing_key = 'order.cancelled.v1'
                    """.formatted(orderId))).isEqualTo(eventId);
        }
    }

    @Test
    void cancellationRejectsUnknownAndNeverConfirmedOrders() {
        assertThat(Api.post("/api/orders/" + UUID.randomUUID() + "/cancel").status()).isEqualTo(404);
        Compose.loadDemoData();
        Api.Response rejected = Api.createOrder(Map.of("KB-001", 1000));
        assertThat(rejected.status()).isEqualTo(409);
        String path = "/api/orders/" + rejected.body().get("orderId").asText();
        assertThat(Api.post(path + "/cancel").status()).isEqualTo(409);
        assertThat(Api.get(path).body().get("status").asText()).isEqualTo("REJECTED");
    }

    @Test
    void pendingCancellationSurvivesOrdersRestartDuringInventoryOutage() {
        Compose.loadDemoData();
        Map<String, Api.Stock> before = Api.stock();
        Api.Response created = Api.createOrder(Map.of("KB-001", 2, "MS-002", 1));
        assertThat(created.status()).isEqualTo(201);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        String path = "/api/orders/" + orderId;
        Api.awaitNotification(orderId);

        Compose.stop("inventory");
        try {
            Api.Response accepted = Api.post(path + "/cancel");
            assertThat(accepted.status()).as("cancellation response: %s", accepted.raw()).isEqualTo(202);
            assertThat(accepted.body().get("status").asText()).isEqualTo("CANCELLATION_PENDING");
            assertThat(Api.get(path).body()).isEqualTo(accepted.body());
            Api.Response replay = Api.post(path + "/cancel");
            assertThat(replay.status()).isEqualTo(202);
            assertThat(replay.body()).isEqualTo(accepted.body());

            var restart = Compose.run(90, "restart", "orders");
            assertThat(restart.exitCode()).as(restart.output()).isZero();
            Await.until("persisted pending order after Orders restart", () -> {
                Api.Response response = Api.get(path);
                return response.status() == 200 && accepted.body().equals(response.body()) ? response : null;
            });
            assertThat(Api.notificationsFor(orderId)).extracting(n -> n.path("type").asText())
                    .containsExactly("ORDER_CONFIRMED");
            assertThat(cancellationEventCount(orderId)).isEqualTo("0");
        } finally {
            Compose.startAndWait("inventory");
        }

        Api.Response cancelled = Await.until("automatic cancellation after Inventory recovery", () -> {
            Api.Response response = Api.get(path);
            return response.status() == 200 && "CANCELLED".equals(response.body().path("status").asText())
                    ? response : null;
        });
        assertThat(Api.stock()).isEqualTo(before);
        assertThat(cancellationEventCount(orderId)).isEqualTo("1");
        JsonNode notifications = Await.until("automatic cancellation notification", () -> {
            JsonNode list = Api.notificationsFor(orderId);
            return list.size() >= 2 ? list : null;
        });
        assertThat(notifications).extracting(n -> n.path("type").asText())
                .containsExactlyInAnyOrder("ORDER_CONFIRMED", "ORDER_CANCELLED");
        Api.Response replay = Api.post(path + "/cancel");
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.body()).isEqualTo(cancelled.body());
    }

    private static String cancellationEventCount(UUID orderId) {
        return Compose.sql("orders_svc", "orders", """
                SELECT count(*) FROM outbox WHERE aggregate_id = '%s' AND routing_key = 'order.cancelled.v1'
                """.formatted(orderId));
    }

    private static GetResponse readEvent(Channel channel, String queue) {
        try {
            return channel.basicGet(queue, true);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
