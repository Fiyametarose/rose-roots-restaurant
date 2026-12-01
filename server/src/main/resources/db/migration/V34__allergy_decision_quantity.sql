ALTER TABLE order_item_allergy_review
    ADD COLUMN affected_quantity integer CHECK (affected_quantity BETWEEN 1 AND 99);

ALTER TABLE order_item_allergy_review
    DROP CONSTRAINT order_item_allergy_review_reason_check,
    ADD CONSTRAINT order_item_allergy_review_decline_requires_reason
        CHECK (decision = 'APPROVE' OR btrim(reason) <> '');
