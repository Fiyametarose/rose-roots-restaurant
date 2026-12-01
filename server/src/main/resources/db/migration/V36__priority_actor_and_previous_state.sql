ALTER TABLE order_priority_audit
    ADD COLUMN previous_enabled boolean,
    ADD COLUMN actor_staff_id uuid REFERENCES staff_account(id);
