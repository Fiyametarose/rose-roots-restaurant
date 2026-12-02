ALTER TABLE order_item_allocation DROP CONSTRAINT order_item_allocation_status_check;
ALTER TABLE order_item_allocation ADD CONSTRAINT order_item_allocation_status_check
    CHECK (status IN ('CLAIMED', 'PREPARING', 'READY', 'RELEASED', 'SERVED', 'COLLECTED'));

ALTER TABLE order_item_allocation DROP CONSTRAINT order_item_allocation_check;
ALTER TABLE order_item_allocation ADD CONSTRAINT order_item_allocation_started_at_check
    CHECK ((status IN ('PREPARING', 'READY', 'SERVED', 'COLLECTED')) = (started_at IS NOT NULL));

ALTER TABLE order_item_allocation_event DROP CONSTRAINT order_item_allocation_event_action_check;
ALTER TABLE order_item_allocation_event ADD CONSTRAINT order_item_allocation_event_action_check
    CHECK (action IN ('CLAIMED', 'STARTED', 'READY', 'RELEASED', 'REASSIGNED', 'HANDOFF'));

ALTER TABLE item_preparation_history
    ADD COLUMN quantity integer CHECK (quantity BETWEEN 1 AND 99);

ALTER TABLE order_handoff DROP CONSTRAINT order_handoff_personal_actor_check;
ALTER TABLE order_handoff ADD CONSTRAINT order_handoff_personal_actor_check CHECK (
    (actor_staff_id IS NULL AND actor_role IS NULL AND previous_status IS NULL)
    OR (actor_staff_id IS NOT NULL AND actor_role IS NOT NULL AND actor_role = 'WAITER'
        AND previous_status IS NOT NULL AND previous_status IN ('READY', 'PREPARING', 'RECEIVED'))
);
