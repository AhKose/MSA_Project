package com.example.notifications.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class NotificationRepository {

    private static final String COLUMNS =
            "id, order_id, event_id, type, channel, message, event_occurred_at, created_at";
    private static final String SELECT_COLUMNS = COLUMNS + ", delivery_option";

    private final JdbcClient jdbc;

    public NotificationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Used by the v1 consumers (order.created.v1, order.cancelled.v1); never changes an existing record.
     *
     * @return true if inserted, false if it already exists: a notification for this event ID (duplicate delivery),
     *         or a notification of the same type for the same order (unique index on order_id, type), e.g. an
     *         ORDER_CONFIRMED notification already created and enriched from order.created.v2
     */
    public boolean insertIfAbsent(Notification n) {
        int rows = jdbc.sql("INSERT INTO notifications (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT DO NOTHING")
                .params(n.id(), n.orderId(), n.eventId(), n.type(), n.channel(), n.message(),
                        Timestamp.from(n.eventOccurredAt()), Timestamp.from(n.createdAt()))
                .update();
        return rows == 1;
    }

    /**
     * Used by the order.created.v2 consumer: creates the order's ORDER_CONFIRMED notification with its delivery option,
     * or, if one exists already (from v1, or an earlier delivery of this v2 event), enriches that same record with the
     * delivery option and message. Its id, event_id, created_at and event_occurred_at stay unchanged. One atomic
     * statement, so concurrent v1/v2 processing and redeliveries always end with exactly one enriched record.
     * <p>
     * PostgreSQL resolves conflicts only on the arbiter index (order_id, type). When two deliveries of the same v2
     * event insert concurrently, the second can instead hit the unique event_id and fail, but only after the first has
     * committed; repeating the statement then finds the row and takes the update path. Must run outside a surrounding
     * transaction (it does: listener statements auto-commit).
     *
     * @return true if this call created the record, false if it enriched an existing one
     */
    public boolean upsertConfirmationWithDeliveryOption(Notification n) {
        for (int attempt = 1; ; attempt++) {
            try {
                return upsertOnce(n);
            } catch (DuplicateKeyException e) {
                if (attempt == 3) {
                    throw e;
                }
            }
        }
    }

    private boolean upsertOnce(Notification n) {
        return jdbc.sql("""
                        INSERT INTO notifications (%s, delivery_option, delivery_event_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (order_id, type) DO UPDATE
                          SET delivery_option = EXCLUDED.delivery_option,
                              delivery_event_id = EXCLUDED.delivery_event_id,
                              message = EXCLUDED.message
                        RETURNING (xmax = 0) AS inserted""".formatted(COLUMNS))
                .params(n.id(), n.orderId(), n.eventId(), n.type(), n.channel(), n.message(),
                        Timestamp.from(n.eventOccurredAt()), Timestamp.from(n.createdAt()), n.deliveryOption(),
                        n.eventId())
                .query(Boolean.class)
                .single();
    }

    public List<Notification> findByOrderId(UUID orderId) {
        return jdbc.sql("SELECT " + SELECT_COLUMNS + " FROM notifications WHERE order_id = ? ORDER BY created_at")
                .param(orderId)
                .query(NotificationRepository::map)
                .list();
    }

    public List<Notification> findLatest(int limit) {
        return jdbc.sql("SELECT " + SELECT_COLUMNS + " FROM notifications ORDER BY created_at DESC LIMIT ?")
                .param(limit)
                .query(NotificationRepository::map)
                .list();
    }

    public Optional<Notification> findById(UUID id) {
        return jdbc.sql("SELECT " + SELECT_COLUMNS + " FROM notifications WHERE id = ?")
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
