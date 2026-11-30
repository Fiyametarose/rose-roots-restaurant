ALTER TABLE catalog_item ADD COLUMN safety_review jsonb;

CREATE TABLE catalog_safety_audit (
    item_id uuid NOT NULL REFERENCES catalog_item(id),
    dish_version bigint NOT NULL,
    changed_by text NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT now(),
    previous_data jsonb,
    resulting_data jsonb NOT NULL,
    PRIMARY KEY (item_id, dish_version)
);
