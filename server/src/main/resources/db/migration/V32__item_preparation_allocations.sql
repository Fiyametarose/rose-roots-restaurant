CREATE TABLE order_item_allocation (
    id uuid PRIMARY KEY,
    item_id uuid NOT NULL REFERENCES accepted_order_item(id),
    chef_id uuid NOT NULL REFERENCES staff_account(id),
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 99),
    status text NOT NULL CHECK (status IN ('CLAIMED', 'PREPARING', 'READY', 'RELEASED')),
    version bigint NOT NULL CHECK (version > 0),
    started_at timestamptz,
    CHECK ((status IN ('PREPARING', 'READY')) = (started_at IS NOT NULL))
);

CREATE INDEX order_item_allocation_item ON order_item_allocation(item_id);

CREATE TABLE order_item_allocation_event (
    allocation_id uuid NOT NULL REFERENCES order_item_allocation(id),
    allocation_version bigint NOT NULL,
    item_version bigint NOT NULL,
    action text NOT NULL CHECK (action IN ('CLAIMED', 'STARTED', 'READY', 'RELEASED', 'REASSIGNED')),
    actor_staff_id uuid REFERENCES staff_account(id),
    actor_credential_id uuid NOT NULL REFERENCES ordering_credential(id),
    previous_chef_id uuid REFERENCES staff_account(id),
    next_chef_id uuid REFERENCES staff_account(id),
    quantity integer NOT NULL,
    reason text,
    occurred_at timestamptz NOT NULL,
    PRIMARY KEY (allocation_id, allocation_version)
);
