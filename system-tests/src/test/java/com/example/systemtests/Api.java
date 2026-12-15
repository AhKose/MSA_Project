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

    /** POST without a request body (e.g. order cancellation). */
    static Response postEmpty(String path) {
        return send(HttpRequest.newBuilder(URI.create(Env.BASE_URL + path)).POST(HttpRequest.BodyPublishers.noBody()));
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

    /** Checkout with an explicit {@code deliveryOption} member (any JSON value); omitted when null. */
    static Response checkout(Map<String, Integer> skuToQuantity, Contact c, Object deliveryOption) {
        List<Map<String, Object>> items = skuToQuantity.entrySet().stream()
                .map(e -> Map.<String, Object>of("sku", e.getKey(), "quantity", e.getValue()))
                .toList();
        Map<String, Object> body = new java.util.LinkedHashMap<>(Map.of(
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
        return Await.until("ORDER_CONFIRMED notification for order " + orderId,
                () -> {
                    JsonNode list = notificationsFor(orderId);
                    return list.isEmpty() ? null : list.get(0);
                });
    }

    /** Bounded polling until the order's ORDER_CONFIRMED notification carries a delivery option (order.created.v2). */
    static JsonNode awaitEnrichedConfirmation(UUID orderId) {
        return Await.until("ORDER_CONFIRMED notification with delivery option for order " + orderId, () -> {
            List<JsonNode> list = notificationsOfType(orderId, "ORDER_CONFIRMED");
            return list.size() == 1 && list.get(0).hasNonNull("deliveryOption") ? list.get(0) : null;
        });
    }

    static Response cancelOrder(UUID orderId) {
        return postEmpty("/api/orders/" + orderId + "/cancel");
    }

    /** Notifications of the given type for the order (e.g. ORDER_CONFIRMED, ORDER_CANCELLED). */
    static List<JsonNode> notificationsOfType(UUID orderId, String type) {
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
            List<JsonNode> list = notificationsOfType(orderId, "ORDER_CANCELLED");
            return list.isEmpty() ? null : list.get(0);
        });
    }
}
