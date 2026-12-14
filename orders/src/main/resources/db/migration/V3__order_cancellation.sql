-- Full cancellation of confirmed orders: CONFIRMED -> CANCELLED after Inventory has released the reservation.
-- The cancellation time is the order's updated_at; order.cancelled.v1 goes through the existing outbox.
ALTER TABLE orders DROP CONSTRAINT orders_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_status_check
    CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED', 'FAILED', 'CANCELLED'));
