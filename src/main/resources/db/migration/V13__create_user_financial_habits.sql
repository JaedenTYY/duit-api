-- V13 (not V12): a V12 profile-assets migration is in progress on another branch.
CREATE TABLE user_financial_habits (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    payment_method VARCHAR(16) NOT NULL CHECK (payment_method IN ('CASH', 'CARD', 'EWALLET', 'MIXED')),
    income_cycle VARCHAR(16) NOT NULL CHECK (income_cycle IN ('MONTHLY', 'BIWEEKLY', 'IRREGULAR', 'ALLOWANCE')),
    top_spend_area VARCHAR(16) NOT NULL CHECK (top_spend_area IN ('FOOD', 'TRANSPORT', 'SHOPPING', 'BILLS', 'FUN')),
    split_frequency VARCHAR(16) NOT NULL CHECK (split_frequency IN ('RARELY', 'MONTHLY', 'WEEKLY')),
    primary_goal VARCHAR(16) NOT NULL CHECK (primary_goal IN ('TRACK', 'SAVE', 'CATCH_UNUSUAL', 'SPLIT_FAIRLY')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
