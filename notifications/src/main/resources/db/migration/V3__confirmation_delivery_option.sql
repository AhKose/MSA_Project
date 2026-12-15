-- Rolling upgrade of order.created (v1 and v2 published side by side): exactly one ORDER_CONFIRMED (and, as before,
-- one ORDER_CANCELLED) notification per order, whichever event version arrives first. The v1 consumer's
-- "insert if absent" then leaves a record created from v2 untouched; the v2 consumer inserts or enriches it.
CREATE UNIQUE INDEX notifications_one_per_order_and_type_idx ON notifications (order_id, type);

-- Delivery option from order.created.v2; NULL while only v1 has been processed (or from an older producer).
ALTER TABLE notifications ADD COLUMN delivery_option TEXT CHECK (delivery_option IN ('STANDARD', 'EXPRESS'));
-- The order.created.v2 event that supplied delivery_option (event_id stays the event that created the record).
ALTER TABLE notifications ADD COLUMN delivery_event_id UUID;
