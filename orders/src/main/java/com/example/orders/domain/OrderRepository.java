package com.example.orders.domain;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OrderRepository {

    private final JdbcClient jdbc;

    public OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Stores a PENDING order, its lines and (for checkout) its delivery details in one transaction. */
    @Transactional
    public void insertPending(UUID id, List<Order.OrderLine> lines, DeliveryDetails delivery,
                              DeliveryOption deliveryOption, Instant now) {
        jdbc.sql("INSERT INTO orders (id, status, created_at, updated_at, delivery_option) VALUES (?, ?, ?, ?, ?)")
                .params(id, OrderStatus.PENDING.name(), Timestamp.from(now), Timestamp.from(now), deliveryOption.name())
                .update();
        for (Order.OrderLine line : lines) {
            jdbc.sql("INSERT INTO order_items (order_id, sku, quantity) VALUES (?, ?, ?)")
                    .params(id, line.sku(), line.quantity())
                    .update();
        }
        if (delivery != null) {
            jdbc.sql("""
                            INSERT INTO order_delivery_details
                              (order_id, customer_name, email, address_line1, address_line2, city, postal_code, country, created_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(id, delivery.customerName(), delivery.email(), delivery.addressLine1(),
                            delivery.addressLine2(), delivery.city(), delivery.postalCode(), delivery.country(),
                            Timestamp.from(now))
                    .update();
        }
    }

    public void updateStatus(UUID id, OrderStatus status, String rejectionReason, Instant now) {
        jdbc.sql("UPDATE orders SET status = ?, rejection_reason = ?, updated_at = ?, cancellation_retry_at = NULL WHERE id = ?")
                .params(status.name(), rejectionReason, Timestamp.from(now), id)
                .update();
    }

    public void markCancellationPending(UUID id, Instant now, Instant retryAt) {
        jdbc.sql("""
                        UPDATE orders SET status = 'CANCELLATION_PENDING', updated_at = ?, cancellation_retry_at = ?
                        WHERE id = ?""")
                .params(Timestamp.from(now), Timestamp.from(retryAt), id)
                .update();
    }

    public void postponeCancellation(UUID id, Instant retryAt) {
        jdbc.sql("UPDATE orders SET cancellation_retry_at = ? WHERE id = ?")
                .params(Timestamp.from(retryAt), id)
                .update();
    }

    /** Must run inside a transaction. Concurrent workers skip orders already being processed. */
    public Optional<UUID> lockNextCancellation(Instant now) {
        return jdbc.sql("""
                        SELECT id FROM orders
                        WHERE status = 'CANCELLATION_PENDING' AND cancellation_retry_at <= ?
                        ORDER BY cancellation_retry_at, id
                        LIMIT 1 FOR UPDATE SKIP LOCKED""")
                .param(Timestamp.from(now))
                .query(UUID.class)
                .optional();
    }

    public Optional<Order> findById(UUID id) {
        return findById(id, false);
    }

    public Optional<Order> findByIdForUpdate(UUID id) {
        return findById(id, true);
    }

    private Optional<Order> findById(UUID id, boolean lock) {
        List<Order.OrderLine> lines = jdbc
                .sql("SELECT sku, quantity FROM order_items WHERE order_id = ? ORDER BY sku")
                .param(id)
                .query((rs, n) -> new Order.OrderLine(rs.getString("sku"), rs.getInt("quantity")))
                .list();
        return jdbc.sql("SELECT id, status, rejection_reason, created_at, updated_at, delivery_option FROM orders WHERE id = ?"
                        + (lock ? " FOR UPDATE" : ""))
                .param(id)
                .query((rs, n) -> new Order(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("rejection_reason"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant(),
                        lines, DeliveryOption.valueOf(rs.getString("delivery_option"))))
                .optional();
    }
}
