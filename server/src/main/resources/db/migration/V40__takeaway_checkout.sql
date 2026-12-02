CREATE TABLE takeaway_checkout (
    session_id uuid PRIMARY KEY REFERENCES dining_session(id),
    quote_id uuid NOT NULL UNIQUE REFERENCES ordering_quote(id),
    payment_id uuid NOT NULL UNIQUE,
    terminal_credential_id uuid NOT NULL REFERENCES ordering_credential(id),
    submission jsonb NOT NULL,
    accepted_order_id uuid UNIQUE REFERENCES accepted_order(id),
    pin_hash text,
    recovery_hash text,
    secret_cipher bytea,
    failed_collection_attempts integer NOT NULL DEFAULT 0 CHECK (failed_collection_attempts >= 0),
    collection_retry_after timestamptz,
    collection_evidence text CHECK (collection_evidence IN ('PIN','RECEIPT_PROOF')),
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (session_id, payment_id) REFERENCES payment_attempt(session_id, id)
);

ALTER TABLE dining_session ADD COLUMN takeaway_payment_first boolean NOT NULL DEFAULT false,
    ADD COLUMN terminal_released_at timestamptz,
    ADD CONSTRAINT dining_session_takeaway_scope
        CHECK (mode = 'TAKEAWAY' OR (NOT takeaway_payment_first AND terminal_released_at IS NULL)),
    ADD CONSTRAINT dining_session_takeaway_release
        CHECK (terminal_released_at IS NULL OR takeaway_payment_first);
DROP INDEX dining_session_one_open;
CREATE UNIQUE INDEX dining_session_one_open ON dining_session(terminal_id)
    WHERE status='OPEN' AND terminal_released_at IS NULL;

CREATE TABLE takeaway_refund (
    item_id uuid PRIMARY KEY REFERENCES accepted_order_item(id),
    payment_id uuid NOT NULL REFERENCES takeaway_checkout(payment_id),
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    returned_at timestamptz,
    returned_by uuid REFERENCES staff_account(id),
    returned_name text,
    returned_role text,
    CHECK ((returned_at IS NULL AND returned_by IS NULL AND returned_name IS NULL AND returned_role IS NULL)
        OR (returned_at IS NOT NULL AND returned_name IS NOT NULL AND returned_role IN ('WAITER','SUPERVISOR','MANAGER')
            AND (returned_role='MANAGER' OR returned_by IS NOT NULL)))
);

CREATE TABLE takeaway_item_rejection (
    item_id uuid PRIMARY KEY REFERENCES accepted_order_item(id),
    chef_id uuid NOT NULL REFERENCES staff_account(id),
    credential_id uuid NOT NULL REFERENCES ordering_credential(id),
    item_version bigint NOT NULL CHECK(item_version > 1),
    order_version bigint NOT NULL CHECK(order_version > 1),
    reason varchar(240) NOT NULL CHECK(length(trim(reason)) > 0),
    rejected_at timestamptz NOT NULL DEFAULT now()
);

-- A Chef's unavailable-item decision is distinct from customer cancellation and allergy decline.
ALTER TABLE accepted_order_item
    ADD COLUMN takeaway_rejected_order_id uuid REFERENCES takeaway_checkout(accepted_order_id),
    ADD CONSTRAINT accepted_item_takeaway_rejection_scope CHECK (
        takeaway_rejected_order_id IS NULL OR
        (takeaway_rejected_order_id=order_id AND NOT customer_cancelled
            AND allergy_review_status<>'DECLINED'));
ALTER TABLE accepted_order_item DROP CONSTRAINT accepted_order_item_check;
ALTER TABLE accepted_order_item ADD CONSTRAINT accepted_item_cancelled_with_reason CHECK (
    (preparation_status='CANCELLED') =
        (allergy_review_status='DECLINED' OR customer_cancelled OR takeaway_rejected_order_id IS NOT NULL));
