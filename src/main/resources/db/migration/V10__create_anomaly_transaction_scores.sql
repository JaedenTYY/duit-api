ALTER TABLE anomaly_alerts
    ADD CONSTRAINT uq_anomaly_alerts_id_user UNIQUE (id, user_id);

ALTER TABLE transactions
    ADD CONSTRAINT uq_transactions_id_occurred_at_user
        UNIQUE (id, occurred_at, user_id);

CREATE TABLE anomaly_transaction_scores (
    transaction_id UUID PRIMARY KEY,
    transaction_occurred_at TIMESTAMPTZ NOT NULL,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    algorithm VARCHAR(64) NOT NULL,
    model_version INTEGER NOT NULL,
    anomaly_score NUMERIC(8,6) NOT NULL CHECK (anomaly_score BETWEEN 0 AND 1),
    threshold NUMERIC(8,6) NOT NULL CHECK (threshold BETWEEN 0 AND 1),
    raw_hst_mass_depth_score DOUBLE PRECISION
        CHECK (raw_hst_mass_depth_score IS NULL OR raw_hst_mass_depth_score >= 0),
    cold_start BOOLEAN NOT NULL,
    is_anomaly BOOLEAN NOT NULL,
    features JSONB NOT NULL,
    title VARCHAR(160) NOT NULL,
    explanation TEXT NOT NULL,
    alert_id UUID,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_anomaly_transaction_scores_alert_owner
        FOREIGN KEY (alert_id, user_id)
        REFERENCES anomaly_alerts (id, user_id)
        ON DELETE SET NULL (alert_id),
    CONSTRAINT fk_anomaly_transaction_scores_transaction_owner
        FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON DELETE CASCADE
);

CREATE INDEX idx_anomaly_transaction_scores_user_processed_at
    ON anomaly_transaction_scores (user_id, processed_at DESC);

CREATE UNIQUE INDEX idx_anomaly_transaction_scores_alert_id
    ON anomaly_transaction_scores (alert_id)
    WHERE alert_id IS NOT NULL;
