CREATE SEQUENCE takeaway_pickup_number AS bigint;

ALTER TABLE staff_account ADD COLUMN waiter_takeaway boolean NOT NULL DEFAULT false;
ALTER TABLE staff_account ADD COLUMN waiter_all_tables boolean NOT NULL DEFAULT false;
UPDATE staff_account a SET waiter_takeaway=true, waiter_all_tables=true
WHERE staff_role='WAITER' AND NOT EXISTS (SELECT 1 FROM waiter_table_assignment WHERE staff_id=a.id);

ALTER TABLE dining_session_closure DROP CONSTRAINT dining_session_closure_actor;
ALTER TABLE dining_session_closure ADD COLUMN automatic_payment_id uuid;
ALTER TABLE dining_session_closure ADD COLUMN receipt_dismissed_at timestamptz;
ALTER TABLE dining_session_closure ADD FOREIGN KEY (session_id,automatic_payment_id)
    REFERENCES payment_attempt(session_id,id);
ALTER TABLE dining_session_closure ADD CONSTRAINT dining_session_closure_actor
    CHECK (num_nonnulls(manager_username,terminal_credential_id,automatic_payment_id)=1);

CREATE INDEX dining_session_terminal_history ON dining_session (terminal_id, created_at, id);
