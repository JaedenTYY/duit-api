CREATE INDEX idx_insights_user_generated_at
    ON insights (user_id, generated_at DESC);
