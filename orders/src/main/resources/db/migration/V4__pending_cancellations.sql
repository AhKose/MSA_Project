ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED', 'FAILED', 'CANCELLATION_PENDING', 'CANCELLED'));

CREATE INDEX orders_pending_cancellations_idx ON orders (updated_at, id) WHERE status = 'CANCELLATION_PENDING';
