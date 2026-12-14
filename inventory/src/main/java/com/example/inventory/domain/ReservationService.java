package com.example.inventory.domain;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * All-or-nothing reservation of the lines of one order.
 * <p>
 * Every product row involved is locked ({@code SELECT ... FOR UPDATE}, in SKU order to avoid deadlocks)
 * before anything is checked or written. If any line cannot be satisfied an exception is thrown before the
 * first write, and the transaction rolls back, so a rejected order never leaves a partial reservation.
 * Reservations are keyed by order ID, which makes the operation idempotent for retries.
 */
@Service
public class ReservationService {

    private final JdbcClient jdbc;

    public ReservationService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Result(Reservation reservation, boolean created) {
    }

    @Transactional
    public Result reserve(UUID orderId, List<Reservation.Line> lines) {
        Optional<Reservation> existing = find(orderId);
        if (existing.isPresent()) {
            if (!Reservation.RESERVED.equals(existing.get().status()) || !sameLines(existing.get().items(), lines)) {
                throw new ReservationConflictException(orderId);
            }
            return new Result(existing.get(), false);
        }

        List<String> skus = lines.stream().map(Reservation.Line::sku).distinct().sorted().toList();
        if (skus.size() != lines.size()) {
            throw new IllegalArgumentException("Each SKU may appear only once per reservation");
        }

        Map<String, Integer> available = new LinkedHashMap<>();
        jdbc.sql("SELECT sku, available FROM products WHERE sku IN (:skus) ORDER BY sku FOR UPDATE")
                .param("skus", skus)
                .query(rs -> {
                    available.put(rs.getString("sku"), rs.getInt("available"));
                });

        List<String> unknown = skus.stream().filter(s -> !available.containsKey(s)).toList();
        if (!unknown.isEmpty()) {
            throw new UnknownProductsException(unknown);
        }

        List<Reservation.Shortage> shortages = new ArrayList<>();
        for (Reservation.Line line : lines) {
            int have = available.get(line.sku());
            if (line.quantity() > have) {
                shortages.add(new Reservation.Shortage(line.sku(), line.quantity(), have));
            }
        }
        if (!shortages.isEmpty()) {
            throw new InsufficientStockException(orderId, shortages);
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jdbc.sql("INSERT INTO reservations (order_id, status, created_at) VALUES (?, 'RESERVED', ?)")
                .params(orderId, Timestamp.from(now))
                .update();
        for (Reservation.Line line : lines) {
            jdbc.sql("UPDATE products SET available = available - ?, updated_at = now() WHERE sku = ?")
                    .params(line.quantity(), line.sku())
                    .update();
            jdbc.sql("INSERT INTO reservation_items (order_id, sku, quantity) VALUES (?, ?, ?)")
                    .params(orderId, line.sku(), line.quantity())
                    .update();
        }
        return new Result(find(orderId).orElseThrow(), true);
    }

    /**
     * Releases the whole reservation of an order (full cancellation): every reserved quantity is added back to the
     * available stock of its own SKU, in one transaction, and the reservation becomes RELEASED.
     * <p>
     * The reservation row is locked first, so concurrent releases of the same order run one after the other and
     * only the first one changes stock. Repeating the call returns the already released reservation unchanged
     * ({@code created = false}), which makes the operation safe to retry.
     *
     * @return the released reservation; its lines are exactly the quantities that were (or had been) released
     * @throws ReservationNotFoundException if no reservation exists for the order
     */
    @Transactional
    public Result release(UUID orderId) {
        String status = jdbc.sql("SELECT status FROM reservations WHERE order_id = ? FOR UPDATE")
                .param(orderId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new ReservationNotFoundException(orderId));
        if (Reservation.RELEASED.equals(status)) {
            return new Result(find(orderId).orElseThrow(), false);
        }

        List<Reservation.Line> lines = find(orderId).orElseThrow().items();
        List<String> skus = lines.stream().map(Reservation.Line::sku).sorted().toList();
        // Same lock order as reserve() (SKU order), so a release and a reservation cannot deadlock.
        jdbc.sql("SELECT sku FROM products WHERE sku IN (:skus) ORDER BY sku FOR UPDATE")
                .param("skus", skus)
                .query(String.class)
                .list();
        for (Reservation.Line line : lines) {
            jdbc.sql("UPDATE products SET available = available + ?, updated_at = now() WHERE sku = ?")
                    .params(line.quantity(), line.sku())
                    .update();
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        jdbc.sql("UPDATE reservations SET status = 'RELEASED', released_at = ? WHERE order_id = ?")
                .params(Timestamp.from(now), orderId)
                .update();
        return new Result(find(orderId).orElseThrow(), true);
    }

    public Optional<Reservation> find(UUID orderId) {
        List<Reservation.Line> lines = jdbc
                .sql("SELECT sku, quantity FROM reservation_items WHERE order_id = ? ORDER BY sku")
                .param(orderId)
                .query((rs, n) -> new Reservation.Line(rs.getString("sku"), rs.getInt("quantity")))
                .list();
        return jdbc.sql("SELECT order_id, status, created_at FROM reservations WHERE order_id = ?")
                .param(orderId)
                .query((rs, n) -> new Reservation(rs.getObject("order_id", UUID.class), rs.getString("status"),
                        rs.getTimestamp("created_at").toInstant(), lines))
                .optional();
    }

    private static boolean sameLines(List<Reservation.Line> a, List<Reservation.Line> b) {
        return a.size() == b.size() && new HashSet<>(a).equals(Set.copyOf(b));
    }

    public static class InsufficientStockException extends RuntimeException {
        private final UUID orderId;
        private final List<Reservation.Shortage> shortages;

        public InsufficientStockException(UUID orderId, List<Reservation.Shortage> shortages) {
            super("Insufficient stock: " + shortages);
            this.orderId = orderId;
            this.shortages = shortages;
        }

        public UUID orderId() {
            return orderId;
        }

        public List<Reservation.Shortage> shortages() {
            return shortages;
        }
    }

    public static class UnknownProductsException extends RuntimeException {
        private final List<String> unknownSkus;

        public UnknownProductsException(List<String> unknownSkus) {
            super("Unknown products: " + unknownSkus);
            this.unknownSkus = unknownSkus;
        }

        public List<String> unknownSkus() {
            return unknownSkus;
        }
    }

    public static class ReservationConflictException extends RuntimeException {
        public ReservationConflictException(UUID orderId) {
            super("A different or already released reservation exists for order " + orderId);
        }
    }

    public static class ReservationNotFoundException extends RuntimeException {
        public ReservationNotFoundException(UUID orderId) {
            super("No reservation exists for order " + orderId);
        }
    }
}
