CREATE TABLE IF NOT EXISTS customer (
    customer_id varchar(64) PRIMARY KEY,
    name text NOT NULL,
    contact text
);
ALTER TABLE customer ADD COLUMN IF NOT EXISTS contact text;

CREATE TABLE IF NOT EXISTS account (
    account_id varchar(64) COLLATE "C" PRIMARY KEY,
    customer_id varchar(64) NOT NULL REFERENCES customer(customer_id),
    balance numeric(19,2) NOT NULL CHECK (balance >= 0 AND balance != 'NaN'::numeric),
    active boolean NOT NULL
);

CREATE TABLE IF NOT EXISTS bank_transaction (
    transaction_id varchar(64) PRIMARY KEY,
    operation text NOT NULL,
    source_request text,
    destination_request text,
    amount_request text NOT NULL,
    channel text NOT NULL,
    source_account_id varchar(64) COLLATE "C" REFERENCES account(account_id),
    destination_account_id varchar(64) COLLATE "C" REFERENCES account(account_id),
    amount numeric(19,2),
    status text NOT NULL CHECK (status IN ('PENDING', 'SUCCESS', 'REJECTED', 'FAILED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completed_at timestamptz,
    CHECK ((status = 'PENDING') = (completed_at IS NULL)),
    CHECK (status <> 'SUCCESS' OR (
        amount IS NOT NULL AND amount > 0 AND amount != 'NaN'::numeric AND
        CASE operation
            WHEN 'DEPOSIT' THEN source_account_id IS NULL AND destination_account_id IS NOT NULL
            WHEN 'WITHDRAWAL' THEN source_account_id IS NOT NULL AND destination_account_id IS NULL
            WHEN 'TRANSFER' THEN source_account_id IS NOT NULL AND destination_account_id IS NOT NULL
                AND source_account_id <> destination_account_id
            ELSE false
        END
    ))
);

CREATE TABLE IF NOT EXISTS transaction_audit (
    audit_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id varchar(64) REFERENCES bank_transaction(transaction_id),
    correlation_id uuid NOT NULL UNIQUE,
    happened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    operation text NOT NULL,
    worker text NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('SUCCESS', 'REJECTED', 'FAILED', 'REPLAY', 'CONFLICT')),
    reason text,
    elapsed_ms bigint NOT NULL CHECK (elapsed_ms >= 0)
);

CREATE TABLE IF NOT EXISTS failed_transaction (
    transaction_id varchar(64) PRIMARY KEY REFERENCES bank_transaction(transaction_id),
    error_category text,
    reason text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
ALTER TABLE failed_transaction ADD COLUMN IF NOT EXISTS error_category text;

CREATE INDEX IF NOT EXISTS account_customer_idx ON account(customer_id);
CREATE INDEX IF NOT EXISTS transaction_source_history_idx ON bank_transaction(source_account_id, completed_at DESC);
CREATE INDEX IF NOT EXISTS transaction_destination_history_idx ON bank_transaction(destination_account_id, completed_at DESC);
CREATE INDEX IF NOT EXISTS transaction_success_day_idx ON bank_transaction(completed_at) WHERE status = 'SUCCESS';
CREATE INDEX IF NOT EXISTS audit_transaction_idx ON transaction_audit(transaction_id);
