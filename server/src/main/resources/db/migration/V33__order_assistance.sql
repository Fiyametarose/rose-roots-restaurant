ALTER TABLE assistance_request ADD COLUMN order_id uuid REFERENCES accepted_order(id);
ALTER TABLE assistance_request DROP CONSTRAINT assistance_request_type_check;
ALTER TABLE assistance_request DROP CONSTRAINT assistance_request_check;
ALTER TABLE assistance_request DROP CONSTRAINT assistance_request_status_check;
ALTER TABLE assistance_request DROP CONSTRAINT assistance_request_check2;
ALTER TABLE assistance_request ADD CHECK (type IN
    ('WAITER','DRINKING_WATER','CUTLERY','NAPKINS','ORDER_HELP','BILL','OTHER','ORDER_ENQUIRY','ORDER_DELAY'));
ALTER TABLE assistance_request ADD CHECK ((order_id IS NOT NULL) = (type IN ('ORDER_ENQUIRY','ORDER_DELAY')));
ALTER TABLE assistance_request ADD CHECK (type IN ('OTHER','ORDER_ENQUIRY','ORDER_DELAY') OR note='');
ALTER TABLE assistance_request ADD CHECK (status IN ('SUBMITTED','ACKNOWLEDGED','IN_PROGRESS','ESCALATED','COMPLETED'));
ALTER TABLE assistance_request ADD CHECK (version >= CASE status WHEN 'SUBMITTED' THEN 1
    WHEN 'ACKNOWLEDGED' THEN 2 WHEN 'IN_PROGRESS' THEN 3 WHEN 'ESCALATED' THEN 3
    ELSE CASE WHEN order_id IS NULL THEN 4 ELSE 3 END END);
CREATE UNIQUE INDEX assistance_one_open_concern ON assistance_request(order_id,type)
    WHERE order_id IS NOT NULL AND status<>'COMPLETED';

ALTER TABLE assistance_transition ADD COLUMN response varchar(240);
ALTER TABLE assistance_transition ADD COLUMN concern_action text;
ALTER TABLE assistance_transition DROP CONSTRAINT assistance_transition_check;
ALTER TABLE assistance_transition ADD CHECK (version>=2 AND (
    concern_action IS NULL AND response IS NULL AND (from_status,to_status) IN
        (('SUBMITTED','ACKNOWLEDGED'),('ACKNOWLEDGED','IN_PROGRESS'),('IN_PROGRESS','COMPLETED'))
    OR concern_action IS NOT NULL AND actor_staff_id IS NOT NULL AND (
        concern_action='ACKNOWLEDGE' AND response IS NULL AND (from_status,to_status)=('SUBMITTED','ACKNOWLEDGED')
        OR concern_action='RESPOND' AND nullif(btrim(response),'') IS NOT NULL AND from_status=to_status
            AND from_status IN ('ACKNOWLEDGED','ESCALATED')
        OR concern_action='ESCALATE' AND response IS NULL AND (from_status,to_status)=('ACKNOWLEDGED','ESCALATED')
        OR concern_action='RESOLVE' AND nullif(btrim(response),'') IS NOT NULL AND to_status='COMPLETED'
            AND from_status IN ('ACKNOWLEDGED','ESCALATED')
    )
));
