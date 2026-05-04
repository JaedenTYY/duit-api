CREATE TABLE receipt_extractions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID REFERENCES users(id) NOT NULL,
    transaction_id UUID,            -- nullable, set after user confirms
    raw_ocr_text TEXT NOT NULL,
    extracted_data JSONB NOT NULL,  -- the structured Claude extraction result
    confidence VARCHAR(20) NOT NULL CHECK (confidence IN ('high','medium','low')),
    status VARCHAR(20) DEFAULT 'pending' CHECK (status IN ('pending','confirmed','discarded')),
    created_at TIMESTAMPTZ DEFAULT NOW()
);
