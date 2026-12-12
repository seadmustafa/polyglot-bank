-- Account numbers come from a sequence, so IBANs are unique without coordination.
CREATE SEQUENCE account_number_seq START WITH 1000000001 INCREMENT BY 1;

CREATE TABLE accounts (
    id                   UUID PRIMARY KEY,
    owner_subject        VARCHAR(64)   NOT NULL,
    customer_id          UUID          NOT NULL,
    account_number       BIGINT        NOT NULL UNIQUE,
    iban                 VARCHAR(34)   NOT NULL UNIQUE,
    currency             VARCHAR(3)    NOT NULL CHECK (currency IN ('TRY', 'EUR')),
    status               VARCHAR(16)   NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    daily_transfer_limit NUMERIC(19,4) NOT NULL CHECK (daily_transfer_limit > 0),
    opened_at            TIMESTAMPTZ   NOT NULL,
    version              BIGINT        NOT NULL DEFAULT 0
);
CREATE INDEX accounts_owner ON accounts (owner_subject, opened_at);

-- One row per (customer, Idempotency-Key): a retried request replays the original result,
-- and the same key with a different body is refused.
CREATE TABLE idempotency_keys (
    owner_subject VARCHAR(64) NOT NULL,
    idem_key      VARCHAR(64) NOT NULL,
    request_hash  VARCHAR(64) NOT NULL,
    account_id    UUID        NOT NULL REFERENCES accounts (id),
    created_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (owner_subject, idem_key)
);

-- Transactional outbox, in Debezium outbox event router column names.
CREATE TABLE outbox (
    id            UUID PRIMARY KEY,
    aggregatetype VARCHAR(64) NOT NULL,
    aggregateid   VARCHAR(64) NOT NULL,
    type          VARCHAR(64) NOT NULL,
    payload       JSONB       NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX outbox_occurred_at ON outbox (occurred_at);
