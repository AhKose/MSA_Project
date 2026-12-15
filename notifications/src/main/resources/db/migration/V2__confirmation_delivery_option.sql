ALTER TABLE notifications ADD COLUMN delivery_option TEXT
    CHECK (delivery_option IN ('STANDARD', 'EXPRESS'));

CREATE UNIQUE INDEX notifications_one_confirmation_per_order_idx ON notifications (order_id)
    WHERE type = 'ORDER_CONFIRMED';
