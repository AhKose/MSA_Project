-- Recoverable full cancellation. A cancellation is first accepted durably (CONFIRMED -> CANCELLATION_PENDING plus a
-- row below, in one transaction). Only after Inventory has confirmed the release does the order become CANCELLED and
-- order.cancelled.v1 go to the outbox. Pending rows are retried by CancellationRecoveryJob, also after a restart.
ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED', 'FAILED', 'CANCELLATION_PENDING', 'CANCELLED'));

CREATE TABLE order_cancellations (
    order_id        UUID        PRIMARY KEY REFERENCES orders (id),
    requested_at    TIMESTAMPTZ NOT NULL,
    -- Release calls to Inventory that have finished (failed or succeeded), inline and by the recovery job.
    attempts        INTEGER     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    -- Earliest time the recovery job may (re)try. Also used as a lease while an attempt is in flight.
    next_attempt_at TIMESTAMPTZ NOT NULL,
    last_error      TEXT,
    -- Set in the same transaction that makes the order CANCELLED.
    completed_at    TIMESTAMPTZ
);

CREATE INDEX order_cancellations_due_idx ON order_cancellations (next_attempt_at) WHERE completed_at IS NULL;
