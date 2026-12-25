-- What the owner's dashboard shows. Neither table has a place for a person, an IP address, a real URL or an amount.
CREATE TABLE system_request_counts (
    day DATE NOT NULL,
    method VARCHAR(10) NOT NULL,
    route VARCHAR(200) NOT NULL,
    status SMALLINT NOT NULL,
    requests BIGINT NOT NULL,
    total_ms BIGINT NOT NULL,
    PRIMARY KEY (day, method, route, status)
);

CREATE TABLE system_errors (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    source VARCHAR(220) NOT NULL,
    status SMALLINT,
    message VARCHAR(300),
    error_type VARCHAR(200),
    location VARCHAR(200),
    request_id UUID
);

CREATE INDEX idx_system_errors_occurred ON system_errors (occurred_at DESC);
