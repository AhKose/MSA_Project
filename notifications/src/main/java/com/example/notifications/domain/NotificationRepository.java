package com.example.notifications.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class NotificationRepository {

    private static final String COLUMNS =
            "id, order_id, event_id, type, channel, message, event_occurred_at, created_at, delivery_option";

    private final JdbcClient jdbc;

    public NotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if inserted, false if a notification for this event ID already exists (duplicate delivery). */
    public boolean insertIfAbsent(Notification n) {
        return insert(n, "ON CONFLICT (event_id) DO NOTHING");
    }

    /** Preserve the first confirmation's identity and enrich it at most once. */
    @Transactional
    public void storeConfirmation(Notification notification) {
        boolean inserted = insert(notification, "ON CONFLICT DO NOTHING");
        if (!inserted && notification.deliveryOption() != null) {
            jdbc.sql("""
                    UPDATE notifications SET delivery_option = ?, message = ?
                    WHERE order_id = ? AND type = 'ORDER_CONFIRMED' AND delivery_option IS NULL
                    """)
                    .params(notification.deliveryOption(), notification.message(), notification.orderId())
                    .update();
        }
    }

    private boolean insert(Notification n, String conflictAction) {
        int rows = jdbc.sql("INSERT INTO notifications (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + conflictAction)
                .params(n.id(), n.orderId(), n.eventId(), n.type(), n.channel(), n.message(),
                        Timestamp.from(n.eventOccurredAt()), Timestamp.from(n.createdAt()), n.deliveryOption())
                .update();
        return rows == 1;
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
