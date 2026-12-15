package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Optional {@code deliveryOption} of {@code POST /api/checkout}, through the public gateway. */
@Tag("smoke")
class DeliveryOptionSmokeTest {

    @BeforeEach
    void freshDemoData() {
        Compose.loadDemoData();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"STANDARD, Standard", "EXPRESS, Express"})
    @DisplayName("checkout with a delivery option: stored, returned by the order lookup, shown in the confirmation")
    void chosenOptionIsStoredAndReturned(String option, String label) {
        Map<String, Api.Stock> before = Api.stock();

        Api.Response created = Api.checkout(Map.of("KB-001", 1), Api.Contact.unique(), option);

        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        assertThat(created.body().get("deliveryOption").asText()).isEqualTo(option);
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        JsonNode order = Api.get("/api/orders/" + orderId).body();
        assertThat(order.get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(order.get("deliveryOption").asText()).as("deliveryOption on GET").isEqualTo(option);
        assertThat(Api.stock().get("KB-001").available()).as("stock reserved as before")
                .isEqualTo(before.get("KB-001").available() - 1);

        JsonNode confirmation = Api.awaitNotification(orderId);
        assertThat(confirmation.get("deliveryOption").asText()).isEqualTo(option);
        assertThat(confirmation.get("message").asText()).contains(orderId.toString()).endsWith("Delivery: " + label + ".");
        assertThat(Api.notificationsFor(orderId)).as("exactly one notification").hasSize(1);
    }

    @Test
    @DisplayName("omitted delivery option selects STANDARD; legacy POST /api/orders uses STANDARD")
    void defaultsToStandard() {
        Api.Response checkout = Api.checkout(Map.of("MS-002", 1), Api.Contact.unique());
        assertThat(checkout.status()).as("checkout without deliveryOption, body=%s", checkout.raw()).isEqualTo(201);
        UUID checkoutId = UUID.fromString(checkout.body().get("orderId").asText());
        assertThat(Api.get("/api/orders/" + checkoutId).body().get("deliveryOption").asText()).isEqualTo("STANDARD");

        Api.Response legacy = Api.createOrder(Map.of("MS-002", 1));
        assertThat(legacy.status()).as("POST /api/orders, body=%s", legacy.raw()).isEqualTo(201);
        assertThat(legacy.body().get("status").asText()).isEqualTo("CONFIRMED");
        UUID legacyId = UUID.fromString(legacy.body().get("orderId").asText());
        assertThat(Api.get("/api/orders/" + legacyId).body().get("deliveryOption").asText()).isEqualTo("STANDARD");

        assertThat(Api.awaitNotification(legacyId).get("deliveryOption").asText()).isEqualTo("STANDARD");
    }

    @ParameterizedTest(name = "\"{0}\"")
    @CsvSource({"OVERNIGHT", "express", "''", "' EXPRESS'"})
    @DisplayName("an explicitly invalid delivery option is rejected with 400 before anything is reserved")
    void invalidOptionIsRejectedBeforeReservation(String value) {
        Map<String, Api.Stock> before = Api.stock();

        Api.Response rejected = Api.checkout(Map.of("KB-001", 1), Api.Contact.unique(), value);

        assertThat(rejected.status()).as("checkout with deliveryOption=%s, body=%s", value, rejected.raw()).isEqualTo(400);
        assertThat(rejected.contentType()).startsWith("application/problem+json");
        assertThat(rejected.body().get("type").asText()).isEqualTo("urn:msa-v0:problem:invalid-order");
        assertThat(rejected.body().get("fieldErrors")).anySatisfy(fe ->
                assertThat(fe.get("field").asText()).isEqualTo("deliveryOption"));
        assertThat(rejected.body().has("orderId")).as("no order is created").isFalse();
        assertThat(Api.stock()).as("stock unchanged").isEqualTo(before);
    }

    @Test
    @DisplayName("a delivery option of the wrong JSON type is rejected with 400 before anything is reserved")
    void wrongTypeIsRejected() {
        Map<String, Api.Stock> before = Api.stock();

        Api.Response number = Api.checkout(Map.of("KB-001", 1), Api.Contact.unique(), 2);
        Api.Response object = Api.checkout(Map.of("KB-001", 1), Api.Contact.unique(), Map.of("type", "EXPRESS"));

        assertThat(number.status()).as("number, body=%s", number.raw()).isEqualTo(400);
        assertThat(object.status()).as("object, body=%s", object.raw()).isEqualTo(400);
        assertThat(Api.stock()).as("stock unchanged").isEqualTo(before);
    }
}
