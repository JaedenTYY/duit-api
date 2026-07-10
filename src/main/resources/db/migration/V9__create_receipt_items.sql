CREATE TABLE receipt_items (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    receipt_extraction_id UUID REFERENCES receipt_extractions(id) ON DELETE CASCADE NOT NULL,
    transaction_id UUID REFERENCES transactions(id),
    name TEXT NOT NULL,
    quantity NUMERIC(12,4) NOT NULL,
    unit_price NUMERIC(12,4) NOT NULL,
    line_total NUMERIC(12,4) NOT NULL,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE INDEX idx_receipt_items_extraction_id ON receipt_items(receipt_extraction_id);
CREATE INDEX idx_receipt_items_transaction_id ON receipt_items(transaction_id);
