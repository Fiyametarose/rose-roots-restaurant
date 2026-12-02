ALTER TABLE takeaway_refund ADD COLUMN return_reason varchar(240)
    CHECK (return_reason IS NULL OR (returned_at IS NOT NULL AND length(trim(return_reason)) > 0));
