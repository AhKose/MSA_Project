package com.example.systemtests;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Minimal client for the Toxiproxy API of the optional {@code inventory-proxy} service (compose profile "faults",
 * proxy "inventory" listening on inventory-proxy:8080 and forwarding to inventory:8080).
 */
final class Toxiproxy {

    static final String PROXY = "inventory";
    static final String DROP_RESPONSES = "drop-inventory-responses";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private Toxiproxy() {
    }

    static void awaitReady() {
        Await.until("Toxiproxy API on 127.0.0.1:" + Env.TOXIPROXY_API_PORT,
                () -> send("GET", "/proxies/" + PROXY, null) == 200 ? Boolean.TRUE : null);
    }

    /**
     * Holds every response from Inventory back (downstream "timeout" toxic with timeout 0): requests still reach
     * Inventory and are processed, but Orders never receives the answer and runs into its read timeout.
     */
    static void dropInventoryResponses() {
        int status = send("POST", "/proxies/" + PROXY + "/toxics", """
                {"name":"%s","type":"timeout","stream":"downstream","toxicity":1.0,"attributes":{"timeout":0}}"""
                .formatted(DROP_RESPONSES));
        if (status != 200) {
            throw new AssertionError("Could not add toxic " + DROP_RESPONSES + ": HTTP " + status);
        }
    }

    /** Removes the toxic; no-op if it does not exist. */
    static void deliverInventoryResponses() {
        send("DELETE", "/proxies/" + PROXY + "/toxics/" + DROP_RESPONSES, null);
    }

    private static int send(String method, String path, String json) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + Env.TOXIPROXY_API_PORT + path))
                .timeout(Duration.ofSeconds(5));
        b = json == null ? b.method(method, HttpRequest.BodyPublishers.noBody())
                : b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json));
        try {
            return HTTP.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            throw new IllegalStateException("Toxiproxy API not reachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
