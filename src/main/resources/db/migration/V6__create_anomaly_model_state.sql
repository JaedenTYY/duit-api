ALTER TABLE anomaly_alerts
    ADD COLUMN title VARCHAR(160) NOT NULL DEFAULT 'Unusual transaction detected',
    ADD COLUMN explanation TEXT NOT NULL DEFAULT 'This transaction differs from your usual spending behaviour.';

CREATE UNIQUE INDEX idx_anomaly_alerts_transaction_id
    ON anomaly_alerts (transaction_id);

CREATE INDEX idx_anomaly_alerts_user_created_at
    ON anomaly_alerts (user_id, created_at DESC);

CREATE TABLE anomaly_models (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    state JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
