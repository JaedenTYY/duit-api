-- Phase D: receipt photos saved to the user's own Google Drive.
-- Duit keeps only the encrypted refresh token (drive.file scope: Duit sees only files it made).
CREATE TABLE drive_connections (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    encrypted_refresh_token TEXT NOT NULL,
    connected_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- The photo itself is never stored; this only records that it reached Drive, so it is uploaded once.
ALTER TABLE receipt_extractions ADD COLUMN drive_file_id VARCHAR(200);
