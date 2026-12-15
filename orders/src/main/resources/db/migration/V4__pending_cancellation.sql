ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED', 'FAILED', 'CANCELLATION_PENDING', 'CANCELLED'));
ALTER TABLE orders ADD COLUMN cancellation_retry_at TIMESTAMPTZ;

CREATE INDEX orders_pending_cancellation_idx ON orders (cancellation_retry_at, id)
    WHERE status = 'CANCELLATION_PENDING';
