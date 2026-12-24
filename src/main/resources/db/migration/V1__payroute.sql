CREATE TABLE routing_policy (
    version bigint PRIMARY KEY CHECK (version > 0),
    strategy text NOT NULL CHECK (strategy IN ('PRIORITY', 'COST')),
    rules jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

INSERT INTO routing_policy (version, strategy, rules) VALUES (1, 'PRIORITY', '[
  {"provider":"northpay","enabled":true,"currencies":["USD","EUR"],"methods":["card"],"minAmount":1,"maxAmount":1000000,"priority":10,"basisPoints":125,"fixedMinor":5},
  {"provider":"riverpay","enabled":true,"currencies":["USD","GBP"],"methods":["card","wallet"],"minAmount":1,"maxAmount":5000000,"priority":20,"basisPoints":85,"fixedMinor":10}
]');

CREATE TABLE payments (
    id uuid PRIMARY KEY,
    merchant text NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 1000000000),
    currency char(3) NOT NULL,
    method_token text NOT NULL,
    merchant_reference text NOT NULL,
    status text NOT NULL CHECK (status IN ('CREATED','PROCESSING','SUCCEEDED','DECLINED','FAILED','UNKNOWN')),
    provider text,
    provider_reference text,
    captured_minor bigint NOT NULL DEFAULT 0 CHECK (captured_minor IN (0, amount_minor)),
    refunded_minor bigint NOT NULL DEFAULT 0 CHECK (refunded_minor >= 0),
    reserved_minor bigint NOT NULL DEFAULT 0 CHECK (reserved_minor >= 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (refunded_minor + reserved_minor <= captured_minor),
    CHECK ((status = 'SUCCEEDED') = (captured_minor = amount_minor AND provider_reference IS NOT NULL))
);
CREATE UNIQUE INDEX payments_provider_reference ON payments(provider, provider_reference)
    WHERE provider_reference IS NOT NULL;

CREATE TABLE refunds (
    id uuid PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES payments(id),
    merchant text NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 1000000000),
    currency char(3) NOT NULL,
    provider text NOT NULL,
    provider_reference text,
    status text NOT NULL CHECK (status IN ('PENDING','PROCESSING','SUCCEEDED','FAILED','UNKNOWN')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((status = 'SUCCEEDED') = (provider_reference IS NOT NULL))
);
CREATE UNIQUE INDEX refunds_provider_reference ON refunds(provider, provider_reference)
    WHERE provider_reference IS NOT NULL;

CREATE TABLE idempotency (
    merchant text NOT NULL,
    operation text NOT NULL CHECK (operation IN ('CHARGE','REFUND')),
    request_key text NOT NULL,
    digest char(64) NOT NULL,
    resource_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant, operation, request_key)
);

CREATE TABLE jobs (
    id uuid PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES payments(id),
    refund_id uuid UNIQUE REFERENCES refunds(id),
    not_before timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_until timestamptz,
    fence bigint NOT NULL DEFAULT 0,
    paused boolean NOT NULL DEFAULT false,
    done boolean NOT NULL DEFAULT false
);
CREATE UNIQUE INDEX jobs_charge_payment ON jobs(payment_id) WHERE refund_id IS NULL;
CREATE INDEX jobs_due ON jobs(not_before, id) WHERE NOT done AND NOT paused;

CREATE TABLE attempts (
    id uuid PRIMARY KEY,
    job_id uuid NOT NULL REFERENCES jobs(id),
    provider text NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    state text NOT NULL CHECK (state IN ('READY','SENT','UNKNOWN','SUCCEEDED','DECLINED','NOT_PROCESSED','FAILED')),
    reason text,
    checks integer NOT NULL DEFAULT 0,
    provider_reference text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (job_id, ordinal),
    UNIQUE (job_id, provider)
);

CREATE TABLE routing_decisions (
    attempt_id uuid PRIMARY KEY REFERENCES attempts(id),
    policy_version bigint NOT NULL REFERENCES routing_policy(version),
    correlation_id uuid NOT NULL,
    ranking jsonb NOT NULL,
    chosen_provider text NOT NULL,
    reason text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE webhook_events (
    provider text NOT NULL,
    event_id text NOT NULL,
    attempt_id uuid NOT NULL,
    digest char(64) NOT NULL,
    disposition text NOT NULL DEFAULT 'RECEIVED',
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (provider, event_id)
);

CREATE TABLE reconciliation_cases (
    attempt_id uuid NOT NULL REFERENCES attempts(id),
    reason text NOT NULL,
    details text NOT NULL,
    opened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    resolved_at timestamptz,
    PRIMARY KEY (attempt_id, reason)
);

CREATE TABLE outbox_events (
    id uuid PRIMARY KEY,
    aggregate_id uuid NOT NULL,
    event_type text NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    not_before timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_until timestamptz,
    fence bigint NOT NULL DEFAULT 0,
    published_at timestamptz
);
CREATE INDEX outbox_due ON outbox_events(not_before, created_at) WHERE published_at IS NULL;
CREATE TABLE consumed_events (
    id uuid PRIMARY KEY,
    payload jsonb NOT NULL,
    consumed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
