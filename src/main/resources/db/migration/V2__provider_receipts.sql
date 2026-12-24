CREATE TABLE provider_receipts (
    provider text NOT NULL,
    operation text NOT NULL CHECK (operation IN ('CHARGE','REFUND')),
    reference text NOT NULL,
    attempt_id uuid NOT NULL UNIQUE REFERENCES attempts(id),
    PRIMARY KEY (provider, operation, reference)
);
