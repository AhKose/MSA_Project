CREATE TABLE notifications (
    id                UUID        PRIMARY KEY,
    order_id          UUID        NOT NULL,  -- reference to Orders' data by ID only (no cross-database FK)
    event_id          UUID        NOT NULL UNIQUE, -- de-duplicates at-least-once deliveries
    type              TEXT        NOT NULL,
    channel           TEXT        NOT NULL,
    message           TEXT        NOT NULL,
    event_occurred_at TIMESTAMPTZ NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL
);

CREATE INDEX notifications_order_id_idx ON notifications (order_id);
