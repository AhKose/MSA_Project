package com.example.systemtests;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Minimal HTTP client for the public APIs, always through the web gateway (the real entry point). */
final class Api {

    static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    record Response(int status, String contentType, String location, JsonNode body, String raw) {
        @Override
        public String toString() {
            return "HTTP " + status + " " + raw;
        }
    }

    record Stock(int available, int reserved) {
    }

    private Api() {
    }

    static Response get(String path) {
        return send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + path)).GET());
    }

    static Response post(String path, Object body) {
        try {
            return send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** POST without a request body (e.g. the cancel action). */
    static Response postEmpty(String path) {
        return send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + path)).POST(HttpRequest.BodyPublishers.noBody()));
    }

    static Response cancel(UUID orderId) {
        return postEmpty("/api/orders/" + orderId + "/cancel");
    }

    private static Response send(HttpRequest.Builder builder) {
        HttpRequest request = builder.header("Accept", "application/json, application/problem+json")
                .timeout(Duration.ofSeconds(15)).build();
        try {
            HttpResponse<String> r = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            String contentType = r.headers().firstValue("Content-Type").orElse("");
            JsonNode body = r.body() == null || r.body().isBlank() || !contentType.contains("json")
                    ? null : JSON.readTree(r.body());
            return new Response(r.statusCode(), r.headers().firstValue("Content-Type").orElse(""),
                    r.headers().firstValue("Location").orElse(null), body, r.body());
        } catch (IOException e) {
            throw new AssertionError(request.method() + " " + request.uri() + " failed: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted", e);
        }
    }

    // ---- convenience calls -------------------------------------------------------------------

    static Response createOrder(Map<String, Integer> skuToQuantity) {
        List<Map<String, Object>> items = skuToQuantity.entrySet().stream()
                .map(e -> Map.<String, Object>of("sku", e.getKey(), "quantity", e.getValue()))
                .toList();
        return post("/api/orders", Map.of("items", items));
    }

    /** Contact and delivery details used by checkout tests; values are unique per call so leaks are detectable. */
    record Contact(String name, String email, String line1, String city, String postalCode, String country) {
        static Contact unique() {
            String tag = UUID.randomUUID().toString().substring(0, 8);
            return new Contact("Test Customer " + tag, "customer-" + tag + "@example.com", tag + " Smoke Street",
                    "Testville", "TS1 2AB", "Testland");
        }
    }

    static Response checkout(Map<String, Integer> skuToQuantity, Contact c) {
        return checkout(skuToQuantity, c, null);
    }

    /** @param deliveryOption top-level {@code deliveryOption} member; null omits it (as clients before T3 do) */
    static Response checkout(Map<String, Integer> skuToQuantity, Contact c, Object deliveryOption) {
        List<Map<String, Object>> items = skuToQuantity.entrySet().stream()
                .map(e -> Map.<String, Object>of("sku", e.getKey(), "quantity", e.getValue()))
                .toList();
        Map<String, Object> body = new HashMap<>(Map.of(
                "items", items,
                "customer", Map.of("name", c.name(), "email", c.email()),
                "deliveryAddress", Map.of("line1", c.line1(), "line2", "", "city", c.city(),
                        "postalCode", c.postalCode(), "country", c.country())));
        if (deliveryOption != null) {
            body.put("deliveryOption", deliveryOption);
        }
        return post("/api/checkout", body);
    }

    static Map<String, Stock> stock() {
        Response r = get("/api/products");
        if (r.status() != 200) {
            throw new AssertionError("GET /api/products expected 200 but was " + r);
        }
        Map<String, Stock> result = new HashMap<>();
        for (JsonNode p : r.body()) {
            result.put(p.get("sku").asText(), new Stock(p.get("available").asInt(), p.get("reserved").asInt()));
        }
        return result;
    }

    static JsonNode notificationsFor(UUID orderId) {
        Response r = get("/api/notifications?orderId=" + orderId);
        if (r.status() != 200) {
            throw new AssertionError("GET /api/notifications expected 200 but was " + r);
        }
        return r.body();
    }

    /** Bounded polling until a notification exists for the order; returns it. */
    static JsonNode awaitNotification(UUID orderId) {
        // Orders publishes order.created v1 and v2; the single confirmation is complete once v2 has been processed
        // (it then carries the delivery option). Waiting for that keeps later equality checks free of races.
        return awaitNotification(orderId, true);
    }

    /** @param withDeliveryOption wait until the confirmation carries a delivery option (order.created.v2 processed) */
    static JsonNode awaitNotification(UUID orderId, boolean withDeliveryOption) {
        return Await.until("ORDER_CONFIRMED notification" + (withDeliveryOption ? " with delivery option" : "")
                        + " for order " + orderId,
                () -> {
                    for (JsonNode n : notificationsFor(orderId)) {
                        if ("ORDER_CONFIRMED".equals(n.path("type").asText())
                                && (!withDeliveryOption || n.path("deliveryOption").isTextual())) {
                            return n;
                        }
                    }
                    return null;
                });
    }

    /** Notifications of the order with the given type (e.g. ORDER_CANCELLED). */
    static List<JsonNode> notificationsFor(UUID orderId, String type) {
        List<JsonNode> result = new java.util.ArrayList<>();
        notificationsFor(orderId).forEach(n -> {
            if (type.equals(n.path("type").asText())) {
                result.add(n);
            }
        });
        return result;
    }

    /** Bounded polling until the order's ORDER_CANCELLED notification exists; returns it. */
    static JsonNode awaitCancellationNotification(UUID orderId) {
        return Await.until("ORDER_CANCELLED notification for order " + orderId, () -> {
            List<JsonNode> list = notificationsFor(orderId, "ORDER_CANCELLED");
            return list.isEmpty() ? null : list.get(0);
        });
    }

    /** Checkout with unique contact details; asserts 201 and returns the new, CONFIRMED order's ID. */
    static UUID confirmedOrder(Map<String, Integer> skuToQuantity) {
        Response r = checkout(skuToQuantity, Contact.unique());
        if (r.status() != 201) {
            throw new AssertionError("checkout expected 201 but was " + r);
        }
        return UUID.fromString(r.body().get("orderId").asText());
    }
}
