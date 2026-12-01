CREATE TABLE cash_payment_review (
    payment_id uuid PRIMARY KEY REFERENCES payment_attempt(id),
    manager_username text NOT NULL,
    reviewed_at timestamptz NOT NULL DEFAULT statement_timestamp()
);
