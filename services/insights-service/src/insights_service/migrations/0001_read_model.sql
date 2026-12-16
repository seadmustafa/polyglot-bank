-- Read model of the ledger (ADR 0011). Every table is rebuilt from ledger.events alone.

-- Events already applied, so a redelivered or replayed event changes nothing.
CREATE TABLE inbox (
    event_id     VARCHAR(200) PRIMARY KEY,
    topic        VARCHAR(200) NOT NULL,
    event_type   VARCHAR(100) NOT NULL,
    processed_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Accounts, so reads can be scoped to the customer who owns them.
CREATE TABLE accounts (
    account_id  UUID        PRIMARY KEY,
    customer_id UUID        NOT NULL,
    iban        VARCHAR(34) NOT NULL,
    currency    VARCHAR(3)  NOT NULL,
    opened_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX accounts_customer ON accounts (customer_id);

-- One row per booked movement on a customer account. No foreign key to accounts: a transfer's
-- credit can arrive before the destination's AccountOpened, because events are ordered per
-- account, not across accounts.
CREATE TABLE entries (
    entry_id                UUID          PRIMARY KEY,
    seq                     BIGINT        GENERATED ALWAYS AS IDENTITY UNIQUE,
    account_id              UUID          NOT NULL,
    direction               VARCHAR(3)    NOT NULL CHECK (direction IN ('IN', 'OUT')),
    amount                  NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    currency                VARCHAR(3)    NOT NULL,
    category                VARCHAR(40)   NOT NULL,
    transfer_id             UUID,
    counterparty_account_id UUID,
    booked_at               TIMESTAMPTZ   NOT NULL,
    event_id                VARCHAR(200)  NOT NULL
);
CREATE INDEX entries_account_booked ON entries (account_id, booked_at, seq);

-- Money held for transfers in flight. The amount can be unknown for a moment when a release
-- is applied before its reservation (a retried event); the reservation fills it in.
CREATE TABLE holds (
    transfer_id UUID          PRIMARY KEY,
    account_id  UUID          NOT NULL,
    amount      NUMERIC(19,4) CHECK (amount > 0),
    currency    VARCHAR(3),
    state       VARCHAR(10)   NOT NULL CHECK (state IN ('ACTIVE', 'COMMITTED', 'RELEASED')),
    updated_at  TIMESTAMPTZ   NOT NULL
);
CREATE INDEX holds_active_account ON holds (account_id) WHERE state = 'ACTIVE';
