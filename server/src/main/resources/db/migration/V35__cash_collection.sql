CREATE TABLE cash_collection (
    payment_id uuid PRIMARY KEY REFERENCES payment_attempt(id),
    staff_id uuid REFERENCES staff_account(id),
    collector_name text NOT NULL,
    collector_role text NOT NULL CHECK (collector_role IN ('WAITER','SUPERVISOR','MANAGER')),
    collected_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    due_minor bigint NOT NULL CHECK (due_minor > 0),
    received_minor bigint NOT NULL CHECK (received_minor >= due_minor),
    change_minor bigint GENERATED ALWAYS AS (received_minor - due_minor) STORED,
    payment_version bigint NOT NULL CHECK (payment_version > 0),
    CHECK ((staff_id IS NULL) = (collector_role = 'MANAGER'))
);
