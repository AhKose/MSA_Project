package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Delivery option at checkout through the gateway: stored, returned, published (v2) and shown in the notification. */
@Tag("smoke")
class DeliveryOptionSmokeTest {

    static final String KEYBOARD = "KB-001";

    @BeforeAll
    static void freshDemoData() {
        Compose.loadDemoData();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"STANDARD", "EXPRESS"})
    @DisplayName("checkout with an explicit delivery option: stored, returned, and named in the one confirmation notification")
    void checkoutWithOption(String option) {
        Map<String, Api.Stock> before = Api.stock();
        Api.Response created = Api.checkout(Map.of(KEYBOARD, 1), Api.Contact.unique(), option);
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        assertThat(created.body().get("deliveryOption").asText()).isEqualTo(option);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());

        JsonNode order = Api.get("/api/orders/" + orderId).body();
        assertThat(order.get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(order.get("deliveryOption").asText()).as("GET /api/orders/{id} deliveryOption").isEqualTo(option);
        assertThat(Api.stock().get(KEYBOARD)).as("stock reserved as before")
                .isEqualTo(new Api.Stock(before.get(KEYBOARD).available() - 1, before.get(KEYBOARD).reserved() + 1));

        assertEnrichedConfirmation(orderId, option);
    }

    @Test
    @DisplayName("checkout without deliveryOption (existing clients) is STANDARD")
    void omittedIsStandard() {
        Api.Response created = Api.checkout(Map.of(KEYBOARD, 1), Api.Contact.unique());
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        assertThat(Api.get("/api/orders/" + orderId).body().get("deliveryOption").asText()).isEqualTo("STANDARD");
        assertEnrichedConfirmation(orderId, "STANDARD");
    }

    @Test
    @DisplayName("explicitly invalid deliveryOption: 400 with a field error, nothing reserved")
    void invalidOptionIs400() {
        Map<String, Api.Stock> before = Api.stock();
        for (Object invalid : new Object[] {"OVERNIGHT", "express", "", 1}) {
            Api.Response rejected = Api.checkout(Map.of(KEYBOARD, 1), Api.Contact.unique(), invalid);
            assertThat(rejected.status()).as("deliveryOption=%s, body=%s", invalid, rejected.raw()).isEqualTo(400);
            assertThat(rejected.body().get("type").asText()).isEqualTo("urn:msa-v0:problem:invalid-order");
            assertThat(rejected.body().get("fieldErrors").get(0).get("field").asText()).isEqualTo("deliveryOption");
        }
        assertThat(Api.stock()).as("stock after rejected checkouts").isEqualTo(before);
    }

    @Test
    @DisplayName("legacy POST /api/orders creates a confirmed STANDARD order")
    void legacyOrderIsStandard() {
        Api.Response created = Api.createOrder(Map.of(KEYBOARD, 1));
        assertThat(created.status()).as("POST /api/orders, body=%s", created.raw()).isEqualTo(201);
        assertThat(created.body().get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(created.body().get("deliveryOption").asText()).isEqualTo("STANDARD");
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        assertThat(Api.get("/api/orders/" + orderId).body().get("deliveryOption").asText()).isEqualTo("STANDARD");
        assertEnrichedConfirmation(orderId, "STANDARD");
    }

    @Test
    @DisplayName("an EXPRESS order is fully cancelled as before and keeps its option")
    void expressOrderCancellation() {
        Api.Response created = Api.checkout(Map.of(KEYBOARD, 2), Api.Contact.unique(), "EXPRESS");
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        assertEnrichedConfirmation(orderId, "EXPRESS");
        Map<String, Api.Stock> before = Api.stock();

        Api.Response cancelled = Api.cancelOrder(orderId);
        assertThat(cancelled.status()).as("cancel, body=%s", cancelled.raw()).isEqualTo(200);
        assertThat(cancelled.body().get("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.body().get("deliveryOption").asText()).isEqualTo("EXPRESS");
        assertThat(Api.stock().get(KEYBOARD))
                .isEqualTo(new Api.Stock(before.get(KEYBOARD).available() + 2, before.get(KEYBOARD).reserved() - 2));
        Api.awaitCancellationNotification(orderId);
        assertThat(Api.notificationsOfType(orderId, "ORDER_CANCELLED")).hasSize(1);
        assertThat(Api.notificationsOfType(orderId, "ORDER_CONFIRMED")).hasSize(1);
    }

    static void assertEnrichedConfirmation(UUID orderId, String option) {
        JsonNode n = Api.awaitEnrichedConfirmation(orderId);
        String label = option.equals("EXPRESS") ? "Express" : "Standard";
        assertThat(n.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(n.get("deliveryOption").asText()).isEqualTo(option);
        assertThat(n.get("message").asText()).as("message names the delivery option").contains("Delivery: " + label + ".");
        assertThat(Api.notificationsOfType(orderId, "ORDER_CONFIRMED")).as("one confirmation per order").hasSize(1);
    }
}
