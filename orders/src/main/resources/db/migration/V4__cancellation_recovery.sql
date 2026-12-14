-- Recoverable full cancellation. A cancellation is first accepted durably (order status CANCELLATION_PENDING plus a row
-- here), then Orders asks Inventory to release the reservation. If Inventory is unavailable or its answer is lost,
-- CancellationRecovery retries the (idempotent) release from this table until Inventory confirms it; only then does the
-- order become CANCELLED and order.cancelled.v1 is written to the outbox.
ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED', 'FAILED', 'CANCELLATION_PENDING', 'CANCELLED'));

CREATE TABLE order_cancellations (
    order_id        UUID        PRIMARY KEY REFERENCES orders (id),
    requested_at    TIMESTAMPTZ NOT NULL,
    -- release attempts made so far (request path and recovery)
    attempts        INTEGER     NOT NULL CHECK (attempts >= 0),
    -- earliest time the recovery job may (re)try; also acts as a lease while an attempt is in flight
    next_attempt_at TIMESTAMPTZ NOT NULL,
    last_error      TEXT,
    -- set together with the order's CANCELLED status, in the same transaction
    completed_at    TIMESTAMPTZ
);

CREATE INDEX order_cancellations_due_idx ON order_cancellations (next_attempt_at) WHERE completed_at IS NULL;
