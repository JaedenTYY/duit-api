CREATE TABLE payment_qr_profiles (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    provider VARCHAR(50) NOT NULL,
    display_name VARCHAR(120) NOT NULL,
    qr_image_url TEXT,
    qr_payload TEXT,
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_qr_profiles_user_id ON payment_qr_profiles(user_id);

CREATE TABLE bills (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    merchant_name TEXT,
    share_token VARCHAR(96) NOT NULL UNIQUE,
    status VARCHAR(20) NOT NULL DEFAULT 'active' CHECK (status IN ('draft', 'active', 'expired', 'closed')),
    currency CHAR(3) NOT NULL DEFAULT 'MYR',
    subtotal NUMERIC(12,4) NOT NULL,
    tax_amount NUMERIC(12,4) NOT NULL DEFAULT 0,
    service_charge NUMERIC(12,4) NOT NULL DEFAULT 0,
    total_amount NUMERIC(12,4) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    payment_qr_profile_id UUID REFERENCES payment_qr_profiles(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_bills_owner_user_id ON bills(owner_user_id);
CREATE INDEX idx_bills_share_token ON bills(share_token);

CREATE TABLE bill_items (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    bill_id UUID NOT NULL REFERENCES bills(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    quantity NUMERIC(12,4) NOT NULL,
    unit_price NUMERIC(12,4) NOT NULL,
    line_total NUMERIC(12,4) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_bill_items_bill_id ON bill_items(bill_id);

CREATE TABLE bill_participants (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    bill_id UUID NOT NULL REFERENCES bills(id) ON DELETE CASCADE,
    display_name VARCHAR(120) NOT NULL,
    participant_token VARCHAR(96) NOT NULL UNIQUE,
    subtotal_share NUMERIC(12,4) NOT NULL DEFAULT 0,
    tax_share NUMERIC(12,4) NOT NULL DEFAULT 0,
    service_charge_share NUMERIC(12,4) NOT NULL DEFAULT 0,
    total_owed NUMERIC(12,4) NOT NULL DEFAULT 0,
    is_paid BOOLEAN NOT NULL DEFAULT FALSE,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_bill_participants_bill_id ON bill_participants(bill_id);
CREATE INDEX idx_bill_participants_token ON bill_participants(participant_token);

CREATE TABLE bill_item_claims (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    participant_id UUID NOT NULL REFERENCES bill_participants(id) ON DELETE CASCADE,
    bill_item_id UUID NOT NULL REFERENCES bill_items(id) ON DELETE CASCADE,
    allocated_amount NUMERIC(12,4) NOT NULL DEFAULT 0,
    selected_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE(participant_id, bill_item_id)
);

CREATE INDEX idx_bill_item_claims_participant_id ON bill_item_claims(participant_id);
CREATE INDEX idx_bill_item_claims_bill_item_id ON bill_item_claims(bill_item_id);
