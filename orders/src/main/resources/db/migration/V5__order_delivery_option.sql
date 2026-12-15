-- Delivery option chosen at checkout. Existing orders and orders created through POST /api/orders get STANDARD.
-- Kept on the order (not in order_delivery_details) because it is part of the order representation and of
-- order.created.v2, while contact and address details are not.
ALTER TABLE orders ADD COLUMN delivery_option TEXT NOT NULL DEFAULT 'STANDARD'
    CHECK (delivery_option IN ('STANDARD', 'EXPRESS'));
