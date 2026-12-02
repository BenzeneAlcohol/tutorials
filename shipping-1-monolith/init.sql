-- What the customer bought. A row here is a paid order that must ship exactly once.
CREATE TABLE orders (
  id         TEXT PRIMARY KEY,                  -- created by the client, never reused
  address    TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The work to do. Saved in the same transaction as its order.
CREATE TABLE jobs (
  id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  order_id   TEXT NOT NULL UNIQUE REFERENCES orders(id),     -- one job per order
  status     TEXT NOT NULL DEFAULT 'waiting' CHECK (status IN ('waiting', 'running', 'done')),
  attempt    INT  NOT NULL DEFAULT 0,           -- increased on each claim, before the warehouse is called
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Every shipment ID the warehouse has told us about. An order can appear more than once on purpose:
-- a unique order_id couldn't stop the warehouse shipping twice, only stop us recording it.
CREATE TABLE shipments (
  shipment_id TEXT PRIMARY KEY,                 -- created by the warehouse
  order_id    TEXT NOT NULL REFERENCES orders(id)
);
