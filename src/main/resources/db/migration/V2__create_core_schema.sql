-- 1. users
CREATE TABLE users (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email VARCHAR(255) UNIQUE NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    full_name VARCHAR(255) NOT NULL,
    preferred_currency CHAR(3) DEFAULT 'MYR',
    is_active BOOLEAN DEFAULT TRUE,
    created_at TIMESTAMPTZ DEFAULT NOW(),
    updated_at TIMESTAMPTZ DEFAULT NOW()
);

-- 2. categories
CREATE TABLE categories (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name VARCHAR(100) UNIQUE NOT NULL,
    icon VARCHAR(50),
    color VARCHAR(7),
    is_system BOOLEAN DEFAULT TRUE,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

-- 3. merchants
CREATE TABLE merchants (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name TEXT NOT NULL,
    canonical VARCHAR(255) NOT NULL UNIQUE,
    category_id UUID REFERENCES categories(id),
    embedding vector(384),
    created_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE INDEX ON merchants USING ivfflat (embedding vector_cosine_ops) WITH (lists = 100);

-- 4. transactions (TimescaleDB hypertable)
CREATE TABLE transactions (
    id UUID DEFAULT gen_random_uuid() NOT NULL,
    user_id UUID REFERENCES users(id) NOT NULL,
    amount NUMERIC(12,4) NOT NULL,
    currency CHAR(3) NOT NULL DEFAULT 'MYR',
    amount_myr NUMERIC(12,4) NOT NULL,
    fx_rate NUMERIC(10,6) NOT NULL DEFAULT 1.000000,
    merchant_id UUID REFERENCES merchants(id),
    category_id UUID REFERENCES categories(id),
    description TEXT,
    source VARCHAR(20) NOT NULL CHECK (source IN ('receipt','manual','import')),
    occurred_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ DEFAULT NOW(),
    PRIMARY KEY (id, occurred_at)
);

SELECT create_hypertable('transactions', 'occurred_at');
CREATE INDEX ON transactions (occurred_at DESC, user_id);

-- 5. insights
CREATE TABLE insights (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID REFERENCES users(id) NOT NULL,
    period_start DATE NOT NULL,
    period_end DATE NOT NULL,
    content JSONB NOT NULL,
    generated_at TIMESTAMPTZ DEFAULT NOW(),
    UNIQUE(user_id, period_start, period_end)
);

-- 6. anomaly_alerts
CREATE TABLE anomaly_alerts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID REFERENCES users(id) NOT NULL,
    transaction_id UUID NOT NULL,
    anomaly_score NUMERIC(8,6) NOT NULL,
    threshold NUMERIC(8,6) NOT NULL,
    features JSONB NOT NULL,
    status VARCHAR(20) DEFAULT 'pending' CHECK (status IN ('pending','confirmed','dismissed')),
    created_at TIMESTAMPTZ DEFAULT NOW()
);

-- 7. Seed data for categories
INSERT INTO categories (name, icon, color, is_system) VALUES
('Food & Dining', '🍔', '#FF5733', TRUE),
('Transport', '🚗', '#33FF57', TRUE),
('Shopping', '🛍️', '#3357FF', TRUE),
('Entertainment', '🎬', '#F333FF', TRUE),
('Health & Medical', '🏥', '#FF33A1', TRUE),
('Utilities', '💡', '#33FFF3', TRUE),
('Salary', '💰', '#33FF8A', TRUE),
('Investment', '📈', '#8A33FF', TRUE),
('Transfer', '💸', '#FF8A33', TRUE),
('Other', '📦', '#999999', TRUE);
