CREATE TABLE journal_transactions (
    id         UUID PRIMARY KEY,
    kind       VARCHAR(24) NOT NULL CHECK (kind IN ('DEPOSIT', 'TRANSFER')),
    reference  VARCHAR(128) NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE journal_postings (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    journal_id       UUID NOT NULL REFERENCES journal_transactions (id),
    account_id       UUID REFERENCES accounts (id),
    system_account  VARCHAR(64),
    direction        VARCHAR(8) NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount           NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    currency         VARCHAR(3) NOT NULL CHECK (currency IN ('TRY', 'EUR')),
    CHECK ((account_id IS NOT NULL AND system_account IS NULL)
        OR (account_id IS NULL AND system_account IS NOT NULL))
);
CREATE INDEX journal_postings_account ON journal_postings (account_id, journal_id);

CREATE TABLE funding_requests (
    owner_subject VARCHAR(64) NOT NULL,
    idem_key      VARCHAR(64) NOT NULL,
    request_hash  VARCHAR(64) NOT NULL,
    journal_id    UUID NOT NULL,
    booked_balance NUMERIC(19,4) NOT NULL,
    available_balance NUMERIC(19,4) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (owner_subject, idem_key)
);

CREATE TABLE reservations (
    transfer_id  UUID PRIMARY KEY,
    account_id   UUID NOT NULL REFERENCES accounts (id),
    amount       NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    currency     VARCHAR(3) NOT NULL CHECK (currency IN ('TRY', 'EUR')),
    status       VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'COMMITTED', 'RELEASED')),
    created_at   TIMESTAMPTZ NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX reservations_active_account ON reservations (account_id) WHERE status = 'ACTIVE';

CREATE TABLE inbox (
    message_id   UUID PRIMARY KEY,
    received_at  TIMESTAMPTZ NOT NULL
);
