-- order.created v2 adds the delivery option. Orders publishes v1 and v2 for every confirmed order; Notifications
-- keeps exactly one ORDER_CONFIRMED notification per order, whichever version arrives first, and stores the
-- delivery option on it once v2 has been processed (NULL while only v1 is known, e.g. from an older Orders).
ALTER TABLE notifications ADD COLUMN delivery_option TEXT CHECK (delivery_option IN ('STANDARD', 'EXPRESS'));

-- One confirmation per order. Also the conflict target that lets v1 (insert, do nothing) and v2 (insert or enrich)
-- meet on the same row atomically, in either order and concurrently.
CREATE UNIQUE INDEX notifications_one_confirmation_per_order_idx
    ON notifications (order_id) WHERE type = 'ORDER_CONFIRMED';
