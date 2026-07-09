CREATE TABLE gmail_connections (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    provider_email VARCHAR(320) NOT NULL,
    encrypted_refresh_token TEXT,
    scopes TEXT NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'connected'
        CHECK (status IN ('connected', 'disconnected')),
    connected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    disconnected_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE email_extractions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    gmail_message_id VARCHAR(255) NOT NULL,
    sender VARCHAR(320) NOT NULL,
    subject VARCHAR(500) NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    merchant_name VARCHAR(255) NOT NULL,
    amount NUMERIC(12,4) NOT NULL CHECK (amount > 0),
    currency CHAR(3) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    suggested_category_id UUID REFERENCES categories(id),
    categorisation_confidence VARCHAR(10)
        CHECK (categorisation_confidence IN ('HIGH', 'MEDIUM', 'LOW')),
    status VARCHAR(20) NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'confirmed', 'skipped')),
    transaction_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, gmail_message_id)
);

CREATE INDEX idx_email_extractions_user_status_received
    ON email_extractions (user_id, status, received_at DESC);
