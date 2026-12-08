CREATE TABLE products (
    sku        TEXT        PRIMARY KEY,
    name       TEXT        NOT NULL,
    available  INTEGER     NOT NULL CHECK (available >= 0),
    updated_at TIMESTAMPTZ NOT NULL
);

-- One reservation per order; the order ID is the idempotency key.
CREATE TABLE reservations (
    order_id   UUID        PRIMARY KEY,
    status     TEXT        NOT NULL CHECK (status IN ('RESERVED')),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE reservation_items (
    order_id UUID    NOT NULL REFERENCES reservations (order_id),
    sku      TEXT    NOT NULL REFERENCES products (sku),
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (order_id, sku)
);

CREATE INDEX reservation_items_sku_idx ON reservation_items (sku);
