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
    void releaseRestoresEachQuantityToItsSkuAndLeavesOtherReservationsAlone() {
        products.upsert(List.of(new ProductRepository.StockLevel("C", "Product C", 5)));
        UUID cancelled = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        reservations.reserve(cancelled, List.of(new Reservation.Line("A", 3), new Reservation.Line("B", 2)));
        reservations.reserve(other, List.of(new Reservation.Line("A", 1)));
        Map<String, Product> before = bySku();

        var result = reservations.release(cancelled);

        assertThat(result.created()).as("first release changes stock").isTrue();
        assertThat(result.reservation().status()).isEqualTo("RELEASED");
        assertThat(result.reservation().releasedAt()).isNotNull();
        assertThat(result.reservation().items())
                .containsExactly(new Reservation.Line("A", 3), new Reservation.Line("B", 2));
        Map<String, Product> after = bySku();
        assertThat(after.get("A").available()).isEqualTo(before.get("A").available() + 3);
        assertThat(after.get("A").reserved()).isEqualTo(before.get("A").reserved() - 3).isEqualTo(1);
        assertThat(after.get("B").available()).isEqualTo(before.get("B").available() + 2);
        assertThat(after.get("B").reserved()).isEqualTo(before.get("B").reserved() - 2).isZero();
        assertThat(after.get("C")).as("product not in the order").isEqualTo(before.get("C"));
        assertThat(reservations.find(other)).get().extracting(Reservation::status).isEqualTo("RESERVED");
    }

    @Test
    void repeatedReleaseIsIdempotent() {
        UUID orderId = UUID.randomUUID();
        reservations.reserve(orderId, List.of(new Reservation.Line("A", 4)));

        var first = reservations.release(orderId);
        var second = reservations.release(orderId);

        assertThat(second.created()).isFalse();
        assertThat(second.reservation()).isEqualTo(first.reservation());
        assertThat(available()).containsEntry("A", 10);
        assertThat(products.findBySku("A")).get().extracting(Product::reserved).isEqualTo(0);
    }

    @Test
    void releasingAnUnknownReservationFailsAndChangesNothing() {
        assertThatThrownBy(() -> reservations.release(UUID.randomUUID()))
                .isInstanceOf(ReservationService.NoSuchReservationException.class);
        assertThat(available()).containsEntry("A", 10).containsEntry("B", 2);
    }

    @Test
    void releasedReservationCannotBeReservedAgain() {
        UUID orderId = UUID.randomUUID();
        List<Reservation.Line> lines = List.of(new Reservation.Line("A", 4));
        reservations.reserve(orderId, lines);
        reservations.release(orderId);

        assertThatThrownBy(() -> reservations.reserve(orderId, lines))
                .isInstanceOf(ReservationService.ReservationConflictException.class);
        assertThat(available()).containsEntry("A", 10);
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

    private Map<String, Product> bySku() {
        return products.findAll().stream().collect(Collectors.toMap(Product::sku, p -> p));
    }

    private Map<String, Integer> available() {
        return products.findAll().stream().collect(Collectors.toMap(Product::sku, Product::available));
    }
}
