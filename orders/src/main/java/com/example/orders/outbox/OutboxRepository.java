package com.example.orders.outbox;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

    public record OutboxMessage(UUID eventId, UUID aggregateId, String eventType, int eventVersion,
                                String routingKey, String payload, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(OutboxMessage m) {
        jdbc.sql("""
                        INSERT INTO outbox (event_id, aggregate_id, event_type, event_version, routing_key, payload, created_at)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)""")
                .params(m.eventId(), m.aggregateId(), m.eventType(), m.eventVersion(), m.routingKey(), m.payload(),
                        Timestamp.from(m.createdAt()))
                .update();
    }

    /** Must run inside a transaction; rows stay locked until it ends, so parallel publishers skip them. */
    public List<OutboxMessage> lockUnpublished(int limit) {
        return jdbc.sql("""
                        SELECT event_id, aggregate_id, event_type, event_version, routing_key, payload::text AS payload, created_at
                        FROM outbox WHERE published_at IS NULL
                        ORDER BY created_at, event_id
                        LIMIT ? FOR UPDATE SKIP LOCKED""")
                .param(limit)
                .query((rs, n) -> new OutboxMessage(
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getInt("event_version"),
                        rs.getString("routing_key"),
                        rs.getString("payload"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    public void markPublished(UUID eventId, Instant now) {
        jdbc.sql("UPDATE outbox SET published_at = ? WHERE event_id = ?")
                .params(Timestamp.from(now), eventId)
                .update();
    }
}
