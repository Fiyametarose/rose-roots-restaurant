ALTER TABLE dining_session_closure ALTER COLUMN manager_username DROP NOT NULL;
ALTER TABLE dining_session_closure ADD COLUMN terminal_credential_id uuid REFERENCES ordering_credential(id);
ALTER TABLE dining_session_closure ADD CONSTRAINT dining_session_closure_actor
    CHECK ((manager_username IS NOT NULL) <> (terminal_credential_id IS NOT NULL));
