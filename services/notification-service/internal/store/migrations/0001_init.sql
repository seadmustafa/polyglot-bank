-- Inbox: every applied event, so a redelivered or replayed event has no second effect.
CREATE TABLE inbox (
    event_id     VARCHAR(200) PRIMARY KEY,
    topic        VARCHAR(100) NOT NULL,
    event_type   VARCHAR(100) NOT NULL,
    processed_at TIMESTAMPTZ  NOT NULL
);

-- What we know about each transfer from TransferInitiated (no full IBAN, no reference).
CREATE TABLE transfers (
    transfer_id      UUID PRIMARY KEY,
    customer_id      UUID        NOT NULL,
    amount           VARCHAR(40) NOT NULL,
    currency         VARCHAR(3)  NOT NULL,
    destination_last VARCHAR(4)  NOT NULL
);

-- One message per customer and event; e-mail delivery state lives on the same row.
CREATE TABLE notifications (
    id              UUID PRIMARY KEY,
    customer_id     UUID          NOT NULL,
    kind            VARCHAR(40)   NOT NULL,
    title           VARCHAR(200)  NOT NULL,
    body            VARCHAR(1000) NOT NULL,
    transfer_id     UUID,
    created_at      TIMESTAMPTZ   NOT NULL,
    email_status    VARCHAR(10)   NOT NULL DEFAULT 'PENDING'
                    CHECK (email_status IN ('PENDING', 'SENT', 'FAILED')),
    email_attempts  INT           NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ   NOT NULL,
    email_error     VARCHAR(300)
);
CREATE INDEX notifications_by_customer ON notifications (customer_id, created_at DESC);
CREATE INDEX notifications_email_due ON notifications (next_attempt_at) WHERE email_status = 'PENDING';
