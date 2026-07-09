CREATE TABLE statement_uploads (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    file_name VARCHAR(255) NOT NULL,
    file_hash CHAR(64) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'confirmed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    confirmed_at TIMESTAMPTZ,
    UNIQUE (user_id, file_hash)
);

CREATE INDEX idx_statement_uploads_user_created
    ON statement_uploads (user_id, created_at DESC);

CREATE TABLE statement_rows (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    upload_id UUID NOT NULL REFERENCES statement_uploads(id) ON DELETE CASCADE,
    row_hash CHAR(64) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    description VARCHAR(500) NOT NULL,
    merchant_name VARCHAR(255) NOT NULL,
    amount NUMERIC(12,4) NOT NULL CHECK (amount > 0),
    currency CHAR(3) NOT NULL,
    direction VARCHAR(10) NOT NULL CHECK (direction IN ('debit', 'credit')),
    suggested_category_id UUID REFERENCES categories(id),
    categorisation_confidence VARCHAR(10)
        CHECK (categorisation_confidence IN ('HIGH', 'MEDIUM', 'LOW')),
    status VARCHAR(20) NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'imported', 'skipped')),
    transaction_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (upload_id, row_hash)
);

CREATE INDEX idx_statement_rows_upload
    ON statement_rows (upload_id, occurred_at ASC);
