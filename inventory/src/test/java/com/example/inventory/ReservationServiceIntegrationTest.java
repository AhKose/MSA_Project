package com.example.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.inventory.domain.Product;
import com.example.inventory.domain.ProductRepository;
import com.example.inventory.domain.Reservation;
import com.example.inventory.domain.ReservationService;

/** Runs against a real PostgreSQL (same major version as Compose). Skipped when Docker is not available. */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class ReservationServiceIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17.12-alpine3.24");

    @Autowired
    ReservationService reservations;

    @Autowired
    ProductRepository products;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void stock() {
        jdbc.sql("DELETE FROM reservation_items").update();
        jdbc.sql("DELETE FROM reservations").update();
        products.upsert(List.of(
                new ProductRepository.StockLevel("A", "Product A", 10),
                new ProductRepository.StockLevel("B", "Product B", 2)));
    }

    @Test
    void reservesAllLinesAndDecrementsStock() {
        UUID orderId = UUID.randomUUID();
        var result = reservations.reserve(orderId, List.of(new Reservation.Line("A", 3), new Reservation.Line("B", 2)));

        assertThat(result.created()).isTrue();
        assertThat(available()).containsEntry("A", 7).containsEntry("B", 0);
        assertThat(products.findBySku("A")).get().extracting(Product::reserved).isEqualTo(3);
    }

    @Test
    void insufficientStockOnOneLineReservesNothing() {
        UUID orderId = UUID.randomUUID();

        assertThatThrownBy(() -> reservations.reserve(orderId,
                List.of(new Reservation.Line("A", 3), new Reservation.Line("B", 3))))
                .isInstanceOfSatisfying(ReservationService.InsufficientStockException.class,
                        e -> assertThat(e.shortages()).containsExactly(new Reservation.Shortage("B", 3, 2)));

        assertThat(available()).containsEntry("A", 10).containsEntry("B", 2);
        assertThat(reservations.find(orderId)).isEmpty();
    }

    @Test
    void unknownProductReservesNothing() {
        assertThatThrownBy(() -> reservations.reserve(UUID.randomUUID(),
                List.of(new Reservation.Line("A", 1), new Reservation.Line("ZZZ", 1))))
                .isInstanceOf(ReservationService.UnknownProductsException.class);
        assertThat(available()).containsEntry("A", 10);
    }

    @Test
    void sameOrderIdIsIdempotent() {
        UUID orderId = UUID.randomUUID();
        List<Reservation.Line> lines = List.of(new Reservation.Line("A", 4));

        assertThat(reservations.reserve(orderId, lines).created()).isTrue();
        assertThat(reservations.reserve(orderId, lines).created()).isFalse();
        assertThat(available()).containsEntry("A", 6);
    }

    @Test
    void releaseRestoresOnlyTheOriginalReservationOnce() {
        UUID orderId = UUID.randomUUID();
        UUID otherOrderId = UUID.randomUUID();
        var lines = List.of(new Reservation.Line("A", 3), new Reservation.Line("B", 2));
        reservations.reserve(orderId, lines);
        reservations.reserve(otherOrderId, List.of(new Reservation.Line("A", 4)));

        assertThat(reservations.release(orderId)).isTrue();
        assertThat(reservations.release(orderId)).isTrue();
        assertThat(reservations.release(UUID.randomUUID())).isFalse();
        assertThat(reservations.find(orderId)).get().satisfies(reservation -> {
            assertThat(reservation.status()).isEqualTo("RELEASED");
            assertThat(reservation.items()).isEqualTo(lines);
        });
        assertThat(reservations.find(otherOrderId)).get().extracting(Reservation::status).isEqualTo("RESERVED");
        assertThatThrownBy(() -> reservations.reserve(orderId, lines))
                .isInstanceOf(ReservationService.ReservationConflictException.class);
        assertThat(available()).containsEntry("A", 6).containsEntry("B", 2);
        assertThat(products.findBySku("A")).get().extracting(Product::reserved).isEqualTo(4);
        assertThat(products.findBySku("B")).get().extracting(Product::reserved).isEqualTo(0);
    }

    @Test
    void catalogFieldsSurviveStockOnlyUpdates() {
        products.upsert(List.of(new ProductRepository.StockLevel("A", "Product A", 10, "A fine product",
                "/images/products/a.svg", "Drawing of product A")));
        products.upsert(List.of(new ProductRepository.StockLevel("A", "Product A", 5)));

        assertThat(products.findBySku("A")).get().satisfies(p -> {
            assertThat(p.available()).isEqualTo(5);
            assertThat(p.description()).isEqualTo("A fine product");
            assertThat(p.imageUrl()).isEqualTo("/images/products/a.svg");
            assertThat(p.imageAlt()).isEqualTo("Drawing of product A");
        });
    }

    private Map<String, Integer> available() {
        return products.findAll().stream().collect(Collectors.toMap(Product::sku, Product::available));
    }
}
