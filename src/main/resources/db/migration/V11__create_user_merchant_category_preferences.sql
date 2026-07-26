CREATE TABLE user_merchant_category_preferences (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    merchant_id UUID NOT NULL REFERENCES merchants(id) ON DELETE CASCADE,
    category_id UUID NOT NULL REFERENCES categories(id),
    source VARCHAR(32) NOT NULL CHECK (
        source IN (
            'TRANSACTION_CREATE',
            'TRANSACTION_EDIT',
            'RECEIPT_REVIEW',
            'STATEMENT_REVIEW',
            'GMAIL_REVIEW',
            'EXPLICIT_API'
        )
    ),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, merchant_id)
);

CREATE INDEX idx_user_merchant_category_preferences_merchant
    ON user_merchant_category_preferences (merchant_id);
