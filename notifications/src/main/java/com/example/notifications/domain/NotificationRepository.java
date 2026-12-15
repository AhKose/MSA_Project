package com.example.notifications.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class NotificationRepository {

    private static final String COLUMNS =
            "id, order_id, event_id, type, channel, message, event_occurred_at, created_at, delivery_option";

    /** What {@link #upsertConfirmationWithDeliveryOption} did. */
    public enum ConfirmationUpsert {
        /** No confirmation existed for the order yet; this one was created with the delivery option. */
        CREATED,
        /** The order's existing confirmation (same id, event ID and creation time) now carries the delivery option. */
        ENRICHED
    }

    private final JdbcClient jdbc;

    public NotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Used by order.created v1 and order.cancelled v1. Atomic; never changes an existing row.
     *
     * @return true if inserted; false if a notification for this event ID already exists (duplicate delivery),
     *         or the order already has its ORDER_CONFIRMED (e.g. created from order.created.v2) or ORDER_CANCELLED
     */
    public boolean insertIfAbsent(Notification n) {
        // No conflict target: covers the unique event_id and the one-per-order partial indexes.
        int rows = jdbc.sql("INSERT INTO notifications (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT DO NOTHING")
                .params(n.id(), n.orderId(), n.eventId(), n.type(), n.channel(), n.message(),
                        Timestamp.from(n.eventOccurredAt()), Timestamp.from(n.createdAt()), n.deliveryOption())
                .update();
        return rows == 1;
    }

    /**
     * Used by order.created v2. In one atomic statement, either creates the order's ORDER_CONFIRMED notification
     * (v2 first) or sets the delivery option and message on the existing one (v1 first, or a v2 re-delivery).
     * The existing row keeps its id, event ID and creation time. PostgreSQL serialises concurrent writers on the
     * one-confirmation-per-order index, so v1 and v2 processed at the same time still end in one enriched row.
     *
     * @param n an ORDER_CONFIRMED notification with {@code deliveryOption} and the matching message
     */
    public ConfirmationUpsert upsertConfirmationWithDeliveryOption(Notification n) {
        if (!"ORDER_CONFIRMED".equals(n.type()) || n.deliveryOption() == null) {
            throw new IllegalArgumentException("Only ORDER_CONFIRMED notifications with a delivery option: " + n);
        }
        boolean inserted = jdbc.sql("INSERT INTO notifications (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (order_id) WHERE type = 'ORDER_CONFIRMED' "
                        + "DO UPDATE SET delivery_option = EXCLUDED.delivery_option, message = EXCLUDED.message "
                        + "RETURNING (xmax = 0) AS inserted")
                .params(n.id(), n.orderId(), n.eventId(), n.type(), n.channel(), n.message(),
                        Timestamp.from(n.eventOccurredAt()), Timestamp.from(n.createdAt()), n.deliveryOption())
                .query(Boolean.class)
                .single();
        return inserted ? ConfirmationUpsert.CREATED : ConfirmationUpsert.ENRICHED;
    }

    public List<Notification> findByOrderId(UUID orderId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM notifications WHERE order_id = ? ORDER BY created_at")
                .param(orderId)
                .query(NotificationRepository::map)
                .list();
    }

    public List<Notification> findLatest(int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM notifications ORDER BY created_at DESC LIMIT ?")
                .param(limit)
                .query(NotificationRepository::map)
                .list();
    }

    public Optional<Notification> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM notifications WHERE id = ?")
                .param(id)
                .query(NotificationRepository::map)
                .optional();
    }

    private static Notification map(ResultSet rs, int rowNum) throws SQLException {
        return new Notification(
                rs.getObject("id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getString("type"),
                rs.getString("channel"),
                rs.getString("message"),
                rs.getTimestamp("event_occurred_at").toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("delivery_option"));
    }
}
