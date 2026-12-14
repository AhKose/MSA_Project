package com.example.orders.domain;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Durable record of accepted full cancellations (table {@code order_cancellations}, owned by Orders). */
@Repository
public class CancellationRepository {

    public record Cancellation(UUID orderId, Instant requestedAt, int attempts, Instant nextAttemptAt,
                               String lastError, Instant completedAt) {
    }

    private final JdbcClient jdbc;

    public CancellationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run in the transaction that moves the order to CANCELLATION_PENDING. */
    public void insert(UUID orderId, Instant requestedAt, Instant firstRetryAt) {
        jdbc.sql("INSERT INTO order_cancellations (order_id, requested_at, next_attempt_at) VALUES (?, ?, ?)")
                .params(orderId, Timestamp.from(requestedAt), Timestamp.from(firstRetryAt))
                .update();
    }

    /**
     * Claims up to {@code limit} unfinished cancellations that are due, by pushing their next attempt to
     * {@code leaseUntil}. One atomic statement; {@code SKIP LOCKED} lets concurrent claimers take different rows,
     * and the lease keeps a claimed row from being picked again while its attempt is still running.
     */
    public List<UUID> claimDue(Instant now, Instant leaseUntil, int limit) {
        return jdbc.sql("""
                        UPDATE order_cancellations SET next_attempt_at = ?
                        WHERE order_id IN (
                            SELECT order_id FROM order_cancellations
                            WHERE completed_at IS NULL AND next_attempt_at <= ?
                            ORDER BY next_attempt_at
                            LIMIT ? FOR UPDATE SKIP LOCKED)
                        RETURNING order_id""")
                .params(Timestamp.from(leaseUntil), Timestamp.from(now), limit)
                .query(UUID.class)
                .list();
    }

    /**
     * Counts a failed attempt and schedules the next one with exponential backoff:
     * {@code initialDelay * 2^(attempts before this failure)}, capped at {@code maxDelay}.
     */
    public void recordFailure(UUID orderId, String error, Instant now, Duration initialDelay, Duration maxDelay) {
        jdbc.sql("""
                        UPDATE order_cancellations
                        SET attempts = attempts + 1,
                            last_error = ?,
                            next_attempt_at = CAST(? AS timestamptz) + make_interval(secs => LEAST(
                                CAST(? AS double precision) * power(2, LEAST(attempts, 30)), CAST(? AS double precision)))
                        WHERE order_id = ? AND completed_at IS NULL""")
                .params(abbreviate(error), Timestamp.from(now), initialDelay.toMillis() / 1000.0,
                        maxDelay.toMillis() / 1000.0, orderId)
                .update();
    }

    /** Must run in the transaction that moves the order to CANCELLED. */
    public void markCompleted(UUID orderId, Instant now) {
        jdbc.sql("UPDATE order_cancellations SET attempts = attempts + 1, completed_at = ? WHERE order_id = ?")
                .params(Timestamp.from(now), orderId)
                .update();
    }

    public Optional<Cancellation> find(UUID orderId) {
        return jdbc.sql("""
                        SELECT order_id, requested_at, attempts, next_attempt_at, last_error, completed_at
                        FROM order_cancellations WHERE order_id = ?""")
                .param(orderId)
                .query((rs, n) -> new Cancellation(
                        rs.getObject("order_id", UUID.class),
                        rs.getTimestamp("requested_at").toInstant(),
                        rs.getInt("attempts"),
                        rs.getTimestamp("next_attempt_at").toInstant(),
                        rs.getString("last_error"),
                        rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant()))
                .optional();
    }

    private static String abbreviate(String s) {
        return s == null || s.length() <= 500 ? s : s.substring(0, 500);
    }
}
