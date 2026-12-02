ALTER TABLE daraja_stk_payment ADD COLUMN receipt_number varchar(32)
    CHECK (receipt_number IS NULL OR (confirmed_at IS NOT NULL AND receipt_number ~ '^[A-Z0-9]{8,32}$'));

CREATE UNIQUE INDEX daraja_stk_receipt_number_unique ON daraja_stk_payment(receipt_number)
    WHERE receipt_number IS NOT NULL;
