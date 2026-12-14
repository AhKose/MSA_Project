package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.example.orders.domain.Order;
import com.example.orders.inventory.InventoryClient;
import com.example.orders.inventory.InventoryUnavailableException;

/**
 * The release call against a real local HTTP server. Every way the answer can fail to arrive must surface as
 * {@link InventoryUnavailableException}, which keeps the cancellation pending and retried.
 */
class InventoryClientReleaseTest {

    private static final Duration TIMEOUT = Duration.ofMillis(500);
    private final UUID orderId = UUID.randomUUID();
    private final AtomicInteger received = new AtomicInteger();
    private HttpServer server;

    private InventoryClient clientFor(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/reservations/" + orderId + "/release", exchange -> {
            received.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            handler.handle(exchange);
        });
        server.start();
        return new InventoryClient(new OrdersProperties(
                "http://127.0.0.1:" + server.getAddress().getPort(), TIMEOUT, "orders.events"));
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void releasedReservationReturnsTheReleasedLines() throws Exception {
        InventoryClient client = clientFor(ex -> {
            assertThat(ex.getRequestMethod()).isEqualTo("POST");
            respond(ex, 200, """
                    {"orderId":"%s","status":"RELEASED","createdAt":"2026-12-01T09:00:00Z",
                     "items":[{"sku":"KB-001","quantity":2},{"sku":"MS-002","quantity":1}]}""".formatted(orderId));
        });

        assertThat(client.release(orderId))
                .containsExactly(new Order.OrderLine("KB-001", 2), new Order.OrderLine("MS-002", 1));
    }

    @Test
    void answerThatArrivesTooLateCountsAsLost() throws Exception {
        InventoryClient client = clientFor(ex -> {
            sleep(TIMEOUT.multipliedBy(4));
            respond(ex, 200, "{\"status\":\"RELEASED\",\"items\":[{\"sku\":\"KB-001\",\"quantity\":1}]}");
        });

        assertThatThrownBy(() -> client.release(orderId)).isInstanceOf(InventoryUnavailableException.class);
        assertThat(received).as("Inventory did receive the release").hasValue(1);
    }

    @Test
    void connectionClosedWithoutAnswerCountsAsLost() throws Exception {
        InventoryClient client = clientFor(ex -> ex.close()); // no status line, no body

        assertThatThrownBy(() -> client.release(orderId)).isInstanceOf(InventoryUnavailableException.class);
        assertThat(received).hasValue(1);
    }

    @Test
    void serverErrorsAndMissingReservationAreNotConfirmations() throws Exception {
        for (int status : new int[] {502, 503, 404}) {
            InventoryClient client = clientFor(ex -> respond(ex, status, "{\"title\":\"x\"}"));
            assertThatThrownBy(() -> client.release(orderId)).as("HTTP %s", status)
                    .isInstanceOf(InventoryUnavailableException.class);
            stop();
        }
        server = null;
    }

    @Test
    void unreachableInventoryIsUnavailable() throws Exception {
        int freePort;
        try (ServerSocket s = new ServerSocket(0)) {
            freePort = s.getLocalPort();
        }
        InventoryClient client = new InventoryClient(new OrdersProperties("http://127.0.0.1:" + freePort, TIMEOUT,
                "orders.events"));

        assertThatThrownBy(() -> client.release(orderId)).isInstanceOf(InventoryUnavailableException.class);
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
