package com.example.orders.inventory;

import java.net.http.HttpClient;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.example.orders.OrdersProperties;
import com.example.orders.domain.Order;

/**
 * HTTP client for the Inventory reservation API (contracts/openapi/inventory-api.yaml).
 * Reservations are idempotent per order ID, so a retried call never reserves twice.
 */
@Component
public class InventoryClient {

    private final RestClient http;

    public InventoryClient(OrdersProperties props) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(props.inventoryTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(props.inventoryTimeout());
        this.http = RestClient.builder().baseUrl(props.inventoryBaseUrl()).requestFactory(factory).build();
    }

    public ReservationOutcome reserve(UUID orderId, List<Order.OrderLine> lines) {
        ReservationRequest body = new ReservationRequest(orderId,
                lines.stream().map(l -> new ReservationItem(l.sku(), l.quantity())).toList());
        try {
            return http.post()
                    .uri("/api/reservations")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON)
                    .body(body)
                    .exchange((request, response) -> {
                        HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
                        if (status == HttpStatus.CREATED || status == HttpStatus.OK) {
                            return new ReservationOutcome.Reserved();
                        }
                        if (status == HttpStatus.CONFLICT) {
                            ReservationProblem p = response.bodyTo(ReservationProblem.class);
                            return new ReservationOutcome.InsufficientStock(
                                    p == null || p.shortages() == null ? List.of() : p.shortages());
                        }
                        if (status == HttpStatus.UNPROCESSABLE_CONTENT) {
                            ReservationProblem p = response.bodyTo(ReservationProblem.class);
                            return new ReservationOutcome.UnknownProducts(
                                    p == null || p.unknownSkus() == null ? List.of() : p.unknownSkus());
                        }
                        throw new InventoryUnavailableException(
                                "Inventory answered " + response.getStatusCode().value(), null);
                    });
        } catch (RestClientException e) {
            throw new InventoryUnavailableException("Inventory could not be reached: " + e.getMessage(), e);
        }
    }

    /**
     * Asks Inventory to release the whole reservation of an order (full cancellation). Idempotent on Inventory's
     * side: repeating the call after a success returns the same released lines without changing stock again.
     *
     * @return the lines Inventory released, one per SKU, with the exact quantities returned to stock
     * @throws InventoryUnavailableException if Inventory cannot be reached, has no reservation for the order,
     *                                       or answers with anything other than 200
     */
    public List<Order.OrderLine> release(UUID orderId) {
        try {
            return http.post()
                    .uri("/api/reservations/{orderId}/release", orderId)
                    .accept(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status != HttpStatus.OK.value()) {
                            throw new InventoryUnavailableException(
                                    "Inventory answered " + status + " to the release of order " + orderId, null);
                        }
                        ReleasedReservation body = response.bodyTo(ReleasedReservation.class);
                        if (body == null || !"RELEASED".equals(body.status()) || body.items() == null
                                || body.items().isEmpty()) {
                            throw new InventoryUnavailableException(
                                    "Inventory returned an unexpected release response for order " + orderId, null);
                        }
                        return body.items().stream().map(i -> new Order.OrderLine(i.sku(), i.quantity())).toList();
                    });
        } catch (RestClientException e) {
            throw new InventoryUnavailableException("Inventory could not be reached: " + e.getMessage(), e);
        }
    }

    record ReservationRequest(UUID orderId, List<ReservationItem> items) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ReleasedReservation(UUID orderId, String status, List<ReservationItem> items) {
    }

    record ReservationItem(String sku, int quantity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ReservationProblem(List<ReservationOutcome.Shortage> shortages, List<String> unknownSkus) {
    }
}
