CREATE TABLE orders (
    id               UUID        PRIMARY KEY,
    status           TEXT        NOT NULL CHECK (status IN ('PENDING', 'CONFIRMED', 'REJECTED', 'FAILED')),
    rejection_reason TEXT,
    created_at       TIMESTAMPTZ NOT NULL,
    updated_at       TIMESTAMPTZ NOT NULL
);

CREATE TABLE order_items (
    order_id UUID    NOT NULL REFERENCES orders (id),
    sku      TEXT    NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (order_id, sku)
);

-- Transactional outbox: written in the same transaction that confirms the order,
-- relayed to RabbitMQ by OutboxPublisher.
CREATE TABLE outbox (
    event_id      UUID        PRIMARY KEY,
    aggregate_id  UUID        NOT NULL REFERENCES orders (id),
    event_type    TEXT        NOT NULL,
    event_version INTEGER     NOT NULL,
    routing_key   TEXT        NOT NULL,
    payload       JSONB       NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    published_at  TIMESTAMPTZ
);

CREATE INDEX outbox_unpublished_idx ON outbox (created_at) WHERE published_at IS NULL;
