ALTER TABLE receipt_extractions
    ADD CONSTRAINT uq_receipt_extractions_split_owner UNIQUE (id, user_id);

ALTER TABLE bills
    ADD COLUMN source_receipt_id UUID,
    ADD COLUMN source_transaction_id UUID,
    ADD COLUMN source_transaction_occurred_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_bills_transaction_source_pair
        CHECK ((source_transaction_id IS NULL) = (source_transaction_occurred_at IS NULL)),
    ADD CONSTRAINT fk_bills_source_receipt
        FOREIGN KEY (source_receipt_id, owner_user_id)
        REFERENCES receipt_extractions (id, user_id)
        ON DELETE SET NULL (source_receipt_id),
    ADD CONSTRAINT fk_bills_source_transaction
        FOREIGN KEY (source_transaction_id, source_transaction_occurred_at, owner_user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL (source_transaction_id, source_transaction_occurred_at);

CREATE UNIQUE INDEX uq_bills_owner_receipt_source ON bills(owner_user_id, source_receipt_id)
    WHERE source_receipt_id IS NOT NULL;
CREATE UNIQUE INDEX uq_bills_owner_transaction_source ON bills(owner_user_id, source_transaction_id)
    WHERE source_transaction_id IS NOT NULL;
