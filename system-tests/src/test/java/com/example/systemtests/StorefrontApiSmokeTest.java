package com.example.systemtests;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** API-level checks of the storefront additions: catalog content and checkout with delivery details. */
@Tag("smoke")
class StorefrontApiSmokeTest {

    @BeforeAll
    static void freshDemoData() {
        Compose.loadDemoData();
    }

    @Test
    @DisplayName("catalog: every demo product has a description, an image served by the web layer and alt text")
    void catalogContent() throws Exception {
        Api.Response products = Api.get("/api/products");
        assertThat(products.status()).isEqualTo(200);
        assertThat(products.body()).as("demo products").hasSizeGreaterThanOrEqualTo(8);
        HttpClient http = HttpClient.newHttpClient();
        for (JsonNode p : products.body()) {
            String sku = p.get("sku").asText();
            assertThat(p.path("description").asText()).as("description of %s", sku).isNotBlank();
            assertThat(p.path("imageAlt").asText()).as("alt text of %s", sku).isNotBlank();
            String imageUrl = p.path("imageUrl").asText();
            assertThat(imageUrl).as("image path of %s", sku).startsWith("/images/products/");
            HttpResponse<Void> image = http.send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + imageUrl)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertThat(image.statusCode()).as("GET %s", imageUrl).isEqualTo(200);
            assertThat(image.headers().firstValue("Content-Type").orElse("")).as("content type of %s", imageUrl)
                    .startsWith("image/svg+xml");
        }
        Api.Response one = Api.get("/api/products/KB-001");
        assertThat(one.status()).isEqualTo(200);
        assertThat(one.body().get("name").asText()).isEqualTo("Mechanical keyboard");
    }

    @Test
    @DisplayName("checkout: confirmed order, details stored only in Orders, not exposed by GET order")
    void checkoutStoresDeliveryDetailsInOrders() {
        Map<String, Api.Stock> before = Api.stock();
        Api.Contact contact = Api.Contact.unique();

        Api.Response created = Api.checkout(Map.of("LS-006", 2), contact);
        assertThat(created.status()).as("POST /api/checkout, body=%s", created.raw()).isEqualTo(201);
        assertThat(created.body().get("status").asText()).isEqualTo("CONFIRMED");
        UUID orderId = UUID.fromString(created.body().get("orderId").asText());
        assertThat(created.location()).isEqualTo("/api/orders/" + orderId);

        assertThat(Api.stock().get("LS-006")).as("stock of LS-006 after checkout").isEqualTo(
                new Api.Stock(before.get("LS-006").available() - 2, before.get("LS-006").reserved() + 2));
        assertThat(Api.get("/api/reservations/" + orderId).status()).as("reservation exists").isEqualTo(200);
        assertThat(Api.awaitNotification(orderId).get("orderId").asText()).isEqualTo(orderId.toString());

        String stored = Compose.sql("orders_svc", "orders",
                "SELECT customer_name, email, address_line1, city, postal_code, country "
                        + "FROM order_delivery_details WHERE order_id = '" + orderId + "'");
        assertThat(stored).as("delivery details row in the Orders database").isEqualTo(String.join("|",
                contact.name(), contact.email(), contact.line1(), contact.city(), contact.postalCode(), contact.country()));

        Api.Response order = Api.get("/api/orders/" + orderId);
        assertThat(order.body().get("deliveryOption").asText()).isEqualTo("STANDARD");
        assertThat(order.raw()).as("GET /api/orders/{id} must not expose contact details")
                .doesNotContain(contact.email(), contact.name(), contact.line1());
    }

    @Test
    void checkoutRejectsInvalidDeliveryOptionsBeforeReservation() {
        var body = Api.checkoutBody(Map.of("KB-001", 1), Api.Contact.unique());
        var before = Api.stock();
        for (Object invalid : new Object[]{"NEXT_DAY", "standard", " EXPRESS ", 1, null}) {
            body.put("deliveryOption", invalid);
            Api.Response response = Api.post("/api/checkout", body);
            assertThat(response.status()).as("deliveryOption=%s, response=%s", invalid, response.raw()).isEqualTo(400);
        }
        assertThat(Api.stock()).isEqualTo(before);
    }

    @Test
    @DisplayName("checkout: Orders validates contact and delivery details and stores nothing on 400")
    void checkoutValidation() {
        Map<String, Api.Stock> before = Api.stock();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", java.util.List.of(Map.of("sku", "KB-001", "quantity", 1)));
        body.put("customer", Map.of("name", " ", "email", "not-an-email"));
        body.put("deliveryAddress", Map.of("line1", "", "city", "", "postalCode", "!", "country", ""));

        Api.Response r = Api.post("/api/checkout", body);
        assertThat(r.status()).as("invalid checkout, body=%s", r.raw()).isEqualTo(400);
        assertThat(r.contentType()).startsWith("application/problem+json");
        java.util.Set<String> fields = new java.util.HashSet<>();
        r.body().get("fieldErrors").forEach(fe -> fields.add(fe.get("field").asText()));
        assertThat(fields).as("fields reported invalid").containsExactlyInAnyOrder("customer.name", "customer.email",
                "deliveryAddress.line1", "deliveryAddress.city", "deliveryAddress.postalCode", "deliveryAddress.country");
        assertThat(Api.stock()).as("stock unchanged after invalid checkout").isEqualTo(before);
    }

    @Test
    @DisplayName("checkout: insufficient stock gives the documented 409 and reserves nothing")
    void checkoutInsufficientStock() {
        Map<String, Api.Stock> before = Api.stock();
        Map<String, Integer> items = new LinkedHashMap<>();
        items.put("KB-001", 1);
        items.put("HP-008", before.get("HP-008").available() + 1);

        Api.Response r = Api.checkout(items, Api.Contact.unique());
        assertThat(r.status()).as("checkout with too many HP-008, body=%s", r.raw()).isEqualTo(409);
        assertThat(r.body().get("type").asText()).isEqualTo("urn:msa-v0:problem:insufficient-stock");
        assertThat(r.body().get("shortages").get(0).get("sku").asText()).isEqualTo("HP-008");
        UUID orderId = UUID.fromString(r.body().get("orderId").asText());
        assertThat(Api.stock()).as("no partial reservation").isEqualTo(before);
        assertThat(Api.get("/api/reservations/" + orderId).status()).as("reservation of rejected checkout").isEqualTo(404);
        assertThat(Api.get("/api/orders/" + orderId).body().get("status").asText()).isEqualTo("REJECTED");
    }

    @Test
    @DisplayName("storefront pages are served on stable URLs")
    void pages() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        for (String path : new String[] {"/", "/products/KB-001", "/cart", "/checkout", "/orders/" + UUID.randomUUID()}) {
            HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(page.statusCode()).as("GET %s", path).isEqualTo(200);
            assertThat(page.body()).as("GET %s", path).contains("<main id=\"main\">");
        }
        HttpResponse<String> missing = http.send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + "/no-such-page")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(missing.statusCode()).isEqualTo(404);
    }
}
