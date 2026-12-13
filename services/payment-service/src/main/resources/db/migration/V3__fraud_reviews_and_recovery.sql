-- Transfers that fraud scoring (or the scorer fallback) held for an analyst.
CREATE TABLE fraud_reviews (
    transfer_id   UUID PRIMARY KEY REFERENCES transfers (id),
    score         DOUBLE PRECISION NOT NULL CHECK (score BETWEEN 0 AND 1),
    reason_codes  VARCHAR(1000) NOT NULL DEFAULT '',
    model_version VARCHAR(40),
    held_at       TIMESTAMPTZ NOT NULL,
    decision      VARCHAR(8) CHECK (decision IN ('APPROVE', 'REJECT')),
    note          VARCHAR(500),
    decided_by    VARCHAR(100),
    decided_at    TIMESTAMPTZ,
    CHECK ((decision IS NULL) = (decided_at IS NULL))
);
CREATE INDEX fraud_reviews_pending ON fraud_reviews (held_at) WHERE decision IS NULL;

-- The recovery job looks for in-flight transfers that stopped moving.
CREATE INDEX transfers_in_flight ON transfers (updated_at)
    WHERE state IN ('INITIATED', 'SCREENING', 'RESERVING', 'SETTLING');
