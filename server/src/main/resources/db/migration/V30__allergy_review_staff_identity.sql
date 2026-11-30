-- Earlier decisions retain their recorded credential identity.
ALTER TABLE order_item_allergy_review
    ADD COLUMN reviewer_staff_id uuid REFERENCES staff_account(id);
