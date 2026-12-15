package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Full cancellation recovers from temporary Inventory failures, against the running stack:
 * <ul>
 *   <li>Inventory unavailable ({@code docker compose stop inventory}), including an Orders restart while pending;</li>
 *   <li>Inventory applies the release but its successful answer is lost (Toxiproxy between Orders and Inventory,
 *       compose profile "faults", Orders recreated with {@code INVENTORY_BASE_URL=http://inventory-proxy:8080}).</li>
 * </ul>
 * Each test restores the default stack in {@code finally}. Events are observed on a separate exclusive queue bound to
 * {@code orders.events}/{@code order.cancelled.v1}.
 */
@Tag("recovery")
class CancellationRecoveryTest {

    /** Recovery needs Inventory back plus at most one retry delay (max 10 s by default). */
    static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);
    static final String KEYBOARD = "KB-001";
    static final String LAMP = "DL-007";

    private Connection connection;
    private Channel channel;
    private String queue;
    private final List<JsonNode> events = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Compose.loadDemoData();
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(Env.RABBIT_HOST);
        f.setPort(Env.RABBIT_PORT);
        f.setVirtualHost(Env.RABBIT_VHOST);
        f.setUsername(Env.RABBIT_USER);
        f.setPassword(Env.RABBIT_PASSWORD);
        f.setAutomaticRecoveryEnabled(false);
        connection = f.newConnection("system-tests-cancellation-recovery");
        channel = connection.createChannel();
        queue = "smoke.order-cancelled-recovery." + UUID.randomUUID();
        channel.queueDeclare(queue, false, true, true, Map.of());
        channel.queueBind(queue, "orders.events", "order.cancelled.v1");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (connection != null && connection.isOpen()) {
            connection.close();
        }
    }

    @Test
    @DisplayName("Inventory unavailable: 202 CANCELLATION_PENDING, survives an Orders restart, completes once Inventory is back")
    void inventoryUnavailable() {
        UUID orderId = confirmedOrder(Map.of(KEYBOARD, 2, LAMP, 1));
        Map<String, Api.Stock> before = Api.stock();

        Compose.stop("inventory");
        try {
            Api.Response accepted = Api.cancelOrder(orderId);
            assertThat(accepted.status()).as("cancel while Inventory is down, body=%s", accepted.raw()).isEqualTo(202);
            assertPendingOrder(accepted.body(), orderId);
            assertThat(Api.get("/api/orders/" + orderId).body().get("status").asText()).isEqualTo("CANCELLATION_PENDING");

            Api.Response retried = Api.cancelOrder(orderId);
            assertThat(retried.status()).as("retry while pending, body=%s", retried.raw()).isEqualTo(202);
            assertThat(retried.body()).as("retry returns the same pending order").isEqualTo(accepted.body());

            // The accepted cancellation is durable: it survives an Orders restart while Inventory is still down.
            Compose.restartAndWait("orders");
            Api.Response afterRestart = Await.until("Orders answering after restart", () -> {
                Api.Response r = Api.get("/api/orders/" + orderId);
                return r.status() == 200 ? r : null;
            });
            assertThat(afterRestart.body().get("status").asText()).as("status after Orders restart")
                    .isEqualTo("CANCELLATION_PENDING");
            assertThat(eventsFor(orderId)).as("no order.cancelled.v1 before Inventory confirmed the release").isEmpty();
            assertThat(Api.notificationsOfType(orderId, "ORDER_CANCELLED")).isEmpty();
        } finally {
            Compose.startAndWait("inventory");
        }

        // No further request: Orders completes the cancellation by itself.
        awaitCancelled(orderId);
        assertExactlyReleased(before, Map.of(KEYBOARD, 2, LAMP, 1));
        assertOneCancellation(orderId, Map.of(KEYBOARD, 2, LAMP, 1));
    }

    @Test
    @DisplayName("Inventory applies the release but its answer is lost: pending, then recovered with the stock released once")
    void lostInventoryResponse() {
        Compose.startProfileService("faults", "inventory-proxy");
        try {
            Toxiproxy.awaitReady();
            Toxiproxy.deliverInventoryResponses();
            Compose.upWithEnv(Map.of("INVENTORY_BASE_URL", "http://inventory-proxy:8080"), "orders");

            UUID orderId = confirmedOrder(Map.of(KEYBOARD, 1, LAMP, 2)); // reserved through the proxy
            Map<String, Api.Stock> before = Api.stock();

            Toxiproxy.dropInventoryResponses();
            Api.Response accepted = Api.cancelOrder(orderId);
            assertThat(accepted.status()).as("cancel with Inventory's answer lost, body=%s", accepted.raw()).isEqualTo(202);
            assertPendingOrder(accepted.body(), orderId);

            // Inventory did apply the release; Orders has no confirmation, so it publishes nothing.
            Api.Response reservation = Api.get("/api/reservations/" + orderId);
            assertThat(reservation.body().get("status").asText()).as("reservation released by Inventory").isEqualTo("RELEASED");
            assertExactlyReleased(before, Map.of(KEYBOARD, 1, LAMP, 2));
            Await.sleep(Duration.ofSeconds(5)); // recovery retries meanwhile; their answers are lost too
            assertThat(Api.get("/api/orders/" + orderId).body().get("status").asText()).isEqualTo("CANCELLATION_PENDING");
            assertThat(Api.cancelOrder(orderId).status()).as("retry while pending").isEqualTo(202);
            assertThat(eventsFor(orderId)).as("no order.cancelled.v1 without confirmation").isEmpty();

            Toxiproxy.deliverInventoryResponses();
            awaitCancelled(orderId);
            assertExactlyReleased(before, Map.of(KEYBOARD, 1, LAMP, 2)); // not released a second time
            assertOneCancellation(orderId, Map.of(KEYBOARD, 1, LAMP, 2));
        } finally {
            try {
                Toxiproxy.deliverInventoryResponses();
            } catch (RuntimeException ignored) {
                // proxy not running
            }
            Compose.upWithEnv(Map.of(), "orders"); // back to http://inventory:8080
            Compose.run(120, "--profile", "faults", "rm", "-s", "-f", "inventory-proxy");
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private static UUID confirmedOrder(Map<String, Integer> items) {
        Api.Response created = Api.createOrder(items);
        assertThat(created.status()).as("POST /api/orders, body=%s", created.raw()).isEqualTo(201);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        Api.awaitNotification(orderId);
        return orderId;
    }

    private static void assertPendingOrder(JsonNode body, UUID orderId) {
        Set<String> fields = new java.util.HashSet<>();
        body.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).as("existing order response shape")
                .isEqualTo(Set.of("orderId", "status", "rejectionReason", "createdAt", "updatedAt", "items",
                        "deliveryOption")); // deliveryOption: additive since Orders API 1.4.0
        assertThat(body.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(body.get("status").asText()).isEqualTo("CANCELLATION_PENDING");
    }

    private static void awaitCancelled(UUID orderId) {
        Await.until("order " + orderId + " CANCELLED without another request", RECOVERY_TIMEOUT, () -> {
            Api.Response r = Api.get("/api/orders/" + orderId);
            return r.status() == 200 && "CANCELLED".equals(r.body().get("status").asText()) ? r : null;
        });
    }

    private static void assertExactlyReleased(Map<String, Api.Stock> before, Map<String, Integer> released) {
        Map<String, Api.Stock> after = Api.stock();
        before.forEach((sku, b) -> {
            int n = released.getOrDefault(sku, 0);
            assertThat(after.get(sku)).as("stock of %s (released %d)", sku, n)
                    .isEqualTo(new Api.Stock(b.available() + n, b.reserved() - n));
        });
    }

    private void assertOneCancellation(UUID orderId, Map<String, Integer> released) {
        Api.Response done = Api.cancelOrder(orderId);
        assertThat(done.status()).as("request after completion, body=%s", done.raw()).isEqualTo(200);
        assertThat(done.body().get("status").asText()).isEqualTo("CANCELLED");

        JsonNode notification = Api.awaitCancellationNotification(orderId);
        assertThat(notification.get("orderId").asText()).isEqualTo(orderId.toString());
        JsonNode event = Await.until("order.cancelled.v1 for " + orderId,
                () -> eventsFor(orderId).isEmpty() ? null : eventsFor(orderId).get(0));
        assertThat(validate(event)).as("schema violations of %s", event).isEmpty();
        Map<String, Integer> items = new LinkedHashMap<>();
        event.at("/data/items").forEach(i -> items.put(i.get("sku").asText(), i.get("quantity").asInt()));
        assertThat(items).as("released quantities in the event").isEqualTo(released);

        // Sentinel: a later cancellation's event and notification arrive after any duplicate of this one would have.
        UUID sentinel = confirmedOrder(Map.of("MS-002", 1));
        assertThat(Api.cancelOrder(sentinel).status()).isEqualTo(200);
        Api.awaitCancellationNotification(sentinel);
        Await.until("sentinel event", () -> eventsFor(sentinel.toString()).isEmpty() ? null : Boolean.TRUE);
        Await.sleep(Duration.ofSeconds(1));
        assertThat(eventsFor(orderId)).as("order.cancelled.v1 events for %s", orderId).hasSize(1);
        assertThat(Api.notificationsOfType(orderId, "ORDER_CANCELLED")).as("cancellation notifications").hasSize(1);
        assertThat(Api.notificationsOfType(orderId, "ORDER_CONFIRMED")).as("confirmation kept").hasSize(1);
    }

    private List<JsonNode> eventsFor(UUID orderId) {
        return eventsFor(orderId.toString());
    }

    private List<JsonNode> eventsFor(String orderId) {
        try {
            GetResponse r;
            while ((r = channel.basicGet(queue, true)) != null) {
                events.add(Api.JSON.readTree(r.getBody()));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return events.stream().filter(e -> orderId.equals(e.at("/data/orderId").asText())).toList();
    }

    private static Set<String> validate(JsonNode payload) {
        try {
            JsonNode schema = Api.JSON.readTree(Files.readString(Env.CONTRACTS_DIR.resolve("events/order-cancelled.v1.schema.json")));
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(schema, SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build())
                    .validate(payload).stream().map(ValidationMessage::getMessage).collect(Collectors.toSet());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
