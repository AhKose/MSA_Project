-- Delivery option chosen at checkout. Existing orders and orders created through the legacy POST /api/orders
-- are STANDARD. Published in order.created.v2 only; order.created.v1 is unchanged.
ALTER TABLE orders ADD COLUMN delivery_option TEXT NOT NULL DEFAULT 'STANDARD'
    CHECK (delivery_option IN ('STANDARD', 'EXPRESS'));
