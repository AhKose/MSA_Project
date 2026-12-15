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

    /** Stores a STANDARD-delivery PENDING order (see the overload). */
    public void insertPending(UUID id, List<Order.OrderLine> lines, DeliveryDetails delivery, Instant now) {
        insertPending(id, lines, delivery, DeliveryOption.STANDARD, now);
    }

    /**
     * Stores a PENDING order with its delivery option, its lines and (for checkout) its delivery details in one
     * transaction.
     */
    @Transactional
    public void insertPending(UUID id, List<Order.OrderLine> lines, DeliveryDetails delivery, DeliveryOption option,
                              Instant now) {
        jdbc.sql("INSERT INTO orders (id, status, created_at, updated_at, delivery_option) VALUES (?, ?, ?, ?, ?)")
                .params(id, OrderStatus.PENDING.name(), Timestamp.from(now), Timestamp.from(now), option.name())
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
        jdbc.sql("UPDATE orders SET status = ?, rejection_reason = ?, updated_at = ? WHERE id = ?")
                .params(status.name(), rejectionReason, Timestamp.from(now), id)
                .update();
    }

    /**
     * CONFIRMED -> CANCELLATION_PENDING as a conditional update: of several concurrent cancellation requests exactly
     * one accepts the cancellation.
     *
     * @return true if this call changed the status
     */
    public boolean markCancellationPending(UUID id, Instant now) {
        return transition(id, OrderStatus.CONFIRMED, OrderStatus.CANCELLATION_PENDING, now);
    }

    /**
     * CANCELLATION_PENDING -> CANCELLED as a conditional update: of the request path and the recovery job, exactly one
     * completes the cancellation (and writes its event).
     *
     * @return true if this call changed the status
     */
    public boolean markCancelled(UUID id, Instant now) {
        return transition(id, OrderStatus.CANCELLATION_PENDING, OrderStatus.CANCELLED, now);
    }

    private boolean transition(UUID id, OrderStatus from, OrderStatus to, Instant now) {
        return jdbc.sql("UPDATE orders SET status = ?, updated_at = ? WHERE id = ? AND status = ?")
                .params(to.name(), Timestamp.from(now), id, from.name())
                .update() == 1;
    }

    public Optional<Order> findById(UUID id) {
        List<Order.OrderLine> lines = jdbc
                .sql("SELECT sku, quantity FROM order_items WHERE order_id = ? ORDER BY sku")
                .param(id)
                .query((rs, n) -> new Order.OrderLine(rs.getString("sku"), rs.getInt("quantity")))
                .list();
        return jdbc.sql("SELECT id, status, rejection_reason, created_at, updated_at, delivery_option FROM orders WHERE id = ?")
                .param(id)
                .query((rs, n) -> new Order(
                        rs.getObject("id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("rejection_reason"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant(),
                        lines,
                        DeliveryOption.valueOf(rs.getString("delivery_option"))))
                .optional();
    }
}
