package com.example.orders.domain;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Durable record of accepted full cancellations ({@code order_cancellations}), owned by Orders.
 * A row without {@code completed_at} means: Inventory has not yet confirmed the release, so it must be retried.
 */
@Repository
public class CancellationRepository {

    public record Cancellation(UUID orderId, Instant requestedAt, int attempts, Instant nextAttemptAt,
                               String lastError, Instant completedAt) {
    }

    private final JdbcClient jdbc;

    public CancellationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records an accepted cancellation whose first release attempt is about to be made by the request itself.
     * {@code nextAttemptAt} keeps the recovery job away from it while that attempt is in flight.
     */
    public void insert(UUID orderId, Instant now, Instant nextAttemptAt) {
        jdbc.sql("""
                        INSERT INTO order_cancellations (order_id, requested_at, attempts, next_attempt_at)
                        VALUES (?, ?, 1, ?)""")
                .params(orderId, Timestamp.from(now), Timestamp.from(nextAttemptAt))
                .update();
    }

    /**
     * Claims up to {@code limit} unfinished cancellations that are due, in one statement: each claimed row gets
     * {@code attempts + 1} and a new {@code next_attempt_at = now + min(maxDelay, initialDelay * 2^attempts)}.
     * The new time doubles as a lease, so a crash during the attempt only delays the next one. Rows locked by a
     * concurrent claimer are skipped.
     *
     * @return the claimed order IDs
     */
    public List<UUID> claimDue(Instant now, int limit, Duration initialDelay, Duration maxDelay) {
        return jdbc.sql("""
                        UPDATE order_cancellations c
                        SET attempts = c.attempts + 1,
                            next_attempt_at = CAST(:now AS timestamptz) + make_interval(secs =>
                                LEAST(CAST(:maxSecs AS double precision),
                                      CAST(:initialSecs AS double precision) * power(2, LEAST(c.attempts, 30))))
                        WHERE c.order_id IN (
                            SELECT order_id FROM order_cancellations
                            WHERE completed_at IS NULL AND next_attempt_at <= CAST(:now AS timestamptz)
                            ORDER BY next_attempt_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED)
                        RETURNING c.order_id""")
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .param("initialSecs", initialDelay.toMillis() / 1000.0)
                .param("maxSecs", maxDelay.toMillis() / 1000.0)
                .query(UUID.class)
                .list();
    }

    public void recordFailure(UUID orderId, String error) {
        jdbc.sql("UPDATE order_cancellations SET last_error = ? WHERE order_id = ? AND completed_at IS NULL")
                .params(error == null ? null : error.substring(0, Math.min(error.length(), 1000)), orderId)
                .update();
    }

    /** Idempotent: only the first call sets {@code completed_at}. */
    public void markCompleted(UUID orderId, Instant now) {
        jdbc.sql("UPDATE order_cancellations SET completed_at = ?, last_error = NULL WHERE order_id = ? AND completed_at IS NULL")
                .params(Timestamp.from(now), orderId)
                .update();
    }

    public Optional<Cancellation> find(UUID orderId) {
        return jdbc.sql("""
                        SELECT order_id, requested_at, attempts, next_attempt_at, last_error, completed_at
                        FROM order_cancellations WHERE order_id = ?""")
                .param(orderId)
                .query((rs, n) -> {
                    Timestamp completed = rs.getTimestamp("completed_at");
                    return new Cancellation(rs.getObject("order_id", UUID.class),
                            rs.getTimestamp("requested_at").toInstant(), rs.getInt("attempts"),
                            rs.getTimestamp("next_attempt_at").toInstant(), rs.getString("last_error"),
                            completed == null ? null : completed.toInstant());
                })
                .optional();
    }
}
