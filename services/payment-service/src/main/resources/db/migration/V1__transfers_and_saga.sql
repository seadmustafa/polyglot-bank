CREATE TABLE transfers (
    id               UUID PRIMARY KEY,
    owner_subject    VARCHAR(64) NOT NULL,
    customer_id      UUID NOT NULL,
    source_account_id UUID NOT NULL,
    destination_iban VARCHAR(34) NOT NULL,
    amount           NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    currency         VARCHAR(3) NOT NULL CHECK (currency IN ('TRY', 'EUR')),
    reference        VARCHAR(140),
    state            VARCHAR(24) NOT NULL CHECK (
                         state IN ('INITIATED', 'SCREENING', 'HELD_FOR_REVIEW', 'RESERVING',
                                   'SETTLING', 'COMPLETED', 'REJECTED', 'FAILED')),
    failure_reason   VARCHAR(32),
    fraud_score      DOUBLE PRECISION,
    fraud_fallback   BOOLEAN NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ NOT NULL,
    updated_at       TIMESTAMPTZ NOT NULL
);
CREATE INDEX transfers_owner_created ON transfers (owner_subject, created_at DESC);

CREATE TABLE idempotency_keys (
    owner_subject VARCHAR(64) NOT NULL,
    idem_key      VARCHAR(64) NOT NULL,
    request_hash  VARCHAR(64) NOT NULL,
    transfer_id   UUID NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (owner_subject, idem_key),
    UNIQUE (transfer_id)
);

CREATE TABLE saga_steps (
    id            UUID PRIMARY KEY,
    transfer_id   UUID NOT NULL REFERENCES transfers (id),
    step_name     VARCHAR(32) NOT NULL,
    status        VARCHAR(16) NOT NULL CHECK (status IN ('STARTED', 'COMPLETED', 'FAILED', 'COMPENSATED')),
    attempt       INTEGER NOT NULL DEFAULT 1,
    detail        JSONB NOT NULL DEFAULT '{}'::JSONB,
    started_at    TIMESTAMPTZ NOT NULL,
    completed_at  TIMESTAMPTZ
);
CREATE INDEX saga_steps_transfer ON saga_steps (transfer_id, started_at);

CREATE TABLE outbox (
    id            UUID PRIMARY KEY,
    aggregatetype VARCHAR(64) NOT NULL,
    aggregateid   VARCHAR(64) NOT NULL,
    type          VARCHAR(64) NOT NULL,
    payload       JSONB NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX outbox_occurred_at ON outbox (occurred_at);

CREATE TABLE inbox (
    message_id  UUID PRIMARY KEY,
    received_at TIMESTAMPTZ NOT NULL
);
