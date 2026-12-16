CREATE TABLE weekly_insight_schedules (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    time_zone TEXT NOT NULL CHECK (char_length(time_zone) BETWEEN 1 AND 100),
    enabled BOOLEAN NOT NULL,
    completed_period_start DATE
);
