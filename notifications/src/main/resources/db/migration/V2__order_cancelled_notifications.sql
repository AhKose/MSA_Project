-- At most one ORDER_CANCELLED notification per order, in addition to the per-event de-duplication (event_id).
CREATE UNIQUE INDEX notifications_one_cancellation_per_order_idx
    ON notifications (order_id) WHERE type = 'ORDER_CANCELLED';
