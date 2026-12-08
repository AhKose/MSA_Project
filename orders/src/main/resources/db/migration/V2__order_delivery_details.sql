-- Checkout contact and delivery details. Owned by Orders only: not published in order.created.v1
-- and not exposed by GET /api/orders/{orderId}.
CREATE TABLE order_delivery_details (
    order_id      UUID        PRIMARY KEY REFERENCES orders (id),
    customer_name TEXT        NOT NULL,
    email         TEXT        NOT NULL,
    address_line1 TEXT        NOT NULL,
    address_line2 TEXT,
    city          TEXT        NOT NULL,
    postal_code   TEXT        NOT NULL,
    country       TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL
);
