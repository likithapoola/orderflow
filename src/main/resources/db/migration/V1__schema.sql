CREATE TABLE product (
    sku       text PRIMARY KEY,
    name      text NOT NULL,
    available integer NOT NULL CHECK (available >= 0)
);

CREATE TABLE customer_order (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id     text NOT NULL,
    idempotency_key text NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (customer_id, idempotency_key)
);
CREATE INDEX order_history ON customer_order (customer_id, id DESC);

CREATE TABLE order_item (
    order_id bigint NOT NULL REFERENCES customer_order,
    sku      text NOT NULL REFERENCES product,
    quantity integer NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (order_id, sku)
);

-- Work for the background worker, written in the same transaction as the order.
CREATE TABLE outbox (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id        bigint NOT NULL REFERENCES customer_order,
    created_at      timestamptz NOT NULL DEFAULT now(),
    processed_at    timestamptz,
    failures        integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text
);
CREATE INDEX outbox_pending ON outbox (id) WHERE processed_at IS NULL;

-- The primary key is what limits an order to one fulfillment, however often its event arrives.
CREATE TABLE fulfillment (
    order_id     bigint PRIMARY KEY REFERENCES customer_order,
    fulfilled_at timestamptz NOT NULL DEFAULT now(),
    deliveries   integer NOT NULL DEFAULT 1
);
