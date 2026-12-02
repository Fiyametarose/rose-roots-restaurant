CREATE TABLE daraja_stk_payment (
    payment_id uuid PRIMARY KEY REFERENCES payment_attempt(id),
    phone varchar(12) NOT NULL,
    dispatch_at timestamptz,
    merchant_request_id varchar(160),
    checkout_request_id varchar(160) UNIQUE,
    last_query_at timestamptz,
    confirmed_at timestamptz
);
