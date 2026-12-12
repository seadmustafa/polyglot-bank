-- Customers: one row per identity-provider subject.
CREATE TABLE customers (
    id                   UUID PRIMARY KEY,
    subject              VARCHAR(64)  NOT NULL UNIQUE,
    email                VARCHAR(254),
    display_name         VARCHAR(100) NOT NULL,
    kyc_status           VARCHAR(32)  NOT NULL
        CHECK (kyc_status IN ('AWAITING_DOCUMENTS', 'IN_REVIEW', 'APPROVED', 'REJECTED')),
    kyc_manual_review    BOOLEAN      NOT NULL DEFAULT FALSE,
    kyc_rejection_reason VARCHAR(32),
    created_at           TIMESTAMPTZ  NOT NULL,
    updated_at           TIMESTAMPTZ  NOT NULL,
    version              BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT rejection_reason_only_when_rejected
        CHECK ((kyc_status = 'REJECTED') = (kyc_rejection_reason IS NOT NULL))
);

-- Transactional outbox. Column names follow Debezium's outbox event router conventions,
-- so the relay added in Phase 3 needs no mapping.
CREATE TABLE outbox (
    id            UUID PRIMARY KEY,
    aggregatetype VARCHAR(64)  NOT NULL,
    aggregateid   VARCHAR(64)  NOT NULL,
    type          VARCHAR(64)  NOT NULL,
    payload       JSONB        NOT NULL,
    occurred_at   TIMESTAMPTZ  NOT NULL
);
CREATE INDEX outbox_occurred_at ON outbox (occurred_at);
