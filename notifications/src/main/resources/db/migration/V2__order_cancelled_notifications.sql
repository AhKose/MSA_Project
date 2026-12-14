-- Full cancellation: at most one ORDER_CANCELLED notification per order, in addition to the per-event
-- de-duplication by event_id. Orders publishes one logical order.cancelled.v1 event per order; this index makes
-- the consumer side hold that guarantee by itself.
CREATE UNIQUE INDEX notifications_one_cancellation_per_order_idx
    ON notifications (order_id) WHERE type = 'ORDER_CANCELLED';
