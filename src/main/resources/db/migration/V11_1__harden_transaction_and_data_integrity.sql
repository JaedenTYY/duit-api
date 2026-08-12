-- Phase 2 Item 2: durable mutation identity, optimistic concurrency and
-- owner-aware source provenance. Production rollout is gated by the
-- read-only integrity preflight documented in docs/TRANSACTION_INTEGRITY.md.

-- Transaction revisions and explicit forward source identities.
ALTER TABLE transactions
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE transactions DROP CONSTRAINT transactions_source_check;
ALTER TABLE transactions
    ADD CONSTRAINT transactions_source_check
        CHECK (source IN ('receipt', 'manual', 'import', 'statement', 'gmail'));

-- A partition-key edit must propagate to every Timescale-aware relationship.
ALTER TABLE anomaly_transaction_scores
    DROP CONSTRAINT fk_anomaly_transaction_scores_transaction_owner;
ALTER TABLE anomaly_transaction_scores
    ADD CONSTRAINT fk_anomaly_transaction_scores_transaction_owner
        FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE CASCADE;

ALTER TABLE anomaly_alerts
    ADD COLUMN transaction_occurred_at TIMESTAMPTZ;

UPDATE anomaly_alerts a
SET transaction_occurred_at = t.occurred_at
FROM transactions t
WHERE t.id = a.transaction_id
  AND t.user_id = a.user_id;

ALTER TABLE anomaly_alerts
    ALTER COLUMN transaction_occurred_at SET NOT NULL,
    ADD CONSTRAINT fk_anomaly_alerts_transaction_owner
        FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE CASCADE;

-- Receipt source identity and authoritative source-to-transaction provenance.
ALTER TABLE receipt_extractions
    ADD COLUMN image_hash CHAR(64),
    ADD COLUMN transaction_occurred_at TIMESTAMPTZ;

UPDATE receipt_extractions r
SET transaction_occurred_at = t.occurred_at
FROM transactions t
WHERE t.id = r.transaction_id
  AND t.user_id = r.user_id;

ALTER TABLE receipt_extractions DROP CONSTRAINT receipt_extractions_status_check;
ALTER TABLE receipt_extractions
    ADD CONSTRAINT receipt_extractions_status_check
        CHECK (status IN ('pending', 'confirmed', 'discarded', 'transaction_deleted')),
    ADD CONSTRAINT receipt_extractions_transaction_link_check
        CHECK (
            (status = 'confirmed' AND transaction_id IS NOT NULL AND transaction_occurred_at IS NOT NULL)
            OR
            (status IN ('pending', 'discarded', 'transaction_deleted')
                AND transaction_id IS NULL AND transaction_occurred_at IS NULL)
        ),
    ADD CONSTRAINT fk_receipt_extractions_transaction_owner
        FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL (transaction_id, transaction_occurred_at),
    ADD CONSTRAINT uq_receipt_extractions_item_link
        UNIQUE (id, transaction_id, transaction_occurred_at);

CREATE UNIQUE INDEX uq_receipt_terminal_image_per_user
    ON receipt_extractions (user_id, image_hash)
    WHERE image_hash IS NOT NULL
      AND status IN ('confirmed', 'transaction_deleted');

ALTER TABLE receipt_items
    ADD COLUMN transaction_occurred_at TIMESTAMPTZ;

UPDATE receipt_items ri
SET transaction_occurred_at = re.transaction_occurred_at
FROM receipt_extractions re
WHERE re.id = ri.receipt_extraction_id
  AND re.transaction_id = ri.transaction_id;

ALTER TABLE receipt_items
    ADD CONSTRAINT receipt_items_transaction_link_check
        CHECK (
            (transaction_id IS NULL AND transaction_occurred_at IS NULL)
            OR
            (transaction_id IS NOT NULL AND transaction_occurred_at IS NOT NULL)
        ),
    ADD CONSTRAINT fk_receipt_items_extraction_transaction
        FOREIGN KEY (receipt_extraction_id, transaction_id, transaction_occurred_at)
        REFERENCES receipt_extractions (id, transaction_id, transaction_occurred_at)
        ON UPDATE CASCADE;

-- Statement row occurrence identity replaces financial similarity identity.
ALTER TABLE statement_uploads
    ADD CONSTRAINT uq_statement_uploads_id_user UNIQUE (id, user_id);

ALTER TABLE statement_rows
    ADD COLUMN source_row_index INTEGER,
    ADD COLUMN user_id UUID,
    ADD COLUMN transaction_occurred_at TIMESTAMPTZ;

WITH ordered_rows AS (
    SELECT id,
           row_number() OVER (PARTITION BY upload_id ORDER BY occurred_at, id) - 1 AS source_row_index
    FROM statement_rows
)
UPDATE statement_rows sr
SET source_row_index = ordered_rows.source_row_index
FROM ordered_rows
WHERE ordered_rows.id = sr.id;

UPDATE statement_rows sr
SET user_id = su.user_id
FROM statement_uploads su
WHERE su.id = sr.upload_id;

UPDATE statement_rows sr
SET transaction_occurred_at = t.occurred_at
FROM transactions t
WHERE t.id = sr.transaction_id
  AND t.user_id = sr.user_id;

ALTER TABLE statement_rows
    ALTER COLUMN source_row_index SET NOT NULL,
    ALTER COLUMN user_id SET NOT NULL,
    DROP CONSTRAINT statement_rows_upload_id_row_hash_key,
    DROP CONSTRAINT statement_rows_status_check,
    ADD CONSTRAINT uq_statement_rows_source_position UNIQUE (upload_id, source_row_index),
    ADD CONSTRAINT fk_statement_rows_upload_owner
        FOREIGN KEY (upload_id, user_id)
        REFERENCES statement_uploads (id, user_id)
        ON DELETE CASCADE,
    ADD CONSTRAINT fk_statement_rows_transaction_owner
        FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL (transaction_id, transaction_occurred_at),
    ADD CONSTRAINT statement_rows_status_check
        CHECK (status IN ('pending', 'imported', 'skipped', 'transaction_deleted')),
    ADD CONSTRAINT statement_rows_transaction_link_check
        CHECK (
            (status = 'imported' AND transaction_id IS NOT NULL AND transaction_occurred_at IS NOT NULL)
            OR
            (status IN ('pending', 'skipped', 'transaction_deleted')
                AND transaction_id IS NULL AND transaction_occurred_at IS NULL)
        );

-- Gmail source provenance and privacy-minimal replay suppression tombstones.
ALTER TABLE email_extractions
    ADD COLUMN transaction_occurred_at TIMESTAMPTZ;

UPDATE email_extractions e
SET transaction_occurred_at = t.occurred_at
FROM transactions t
WHERE t.id = e.transaction_id
  AND t.user_id = e.user_id;

ALTER TABLE email_extractions DROP CONSTRAINT email_extractions_status_check;
ALTER TABLE email_extractions
    ADD CONSTRAINT email_extractions_status_check
        CHECK (status IN ('pending', 'confirmed', 'skipped', 'transaction_deleted')),
    ADD CONSTRAINT fk_email_extractions_transaction_owner
        FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL (transaction_id, transaction_occurred_at),
    ADD CONSTRAINT email_extractions_transaction_link_check
        CHECK (
            (status = 'confirmed' AND transaction_id IS NOT NULL AND transaction_occurred_at IS NOT NULL)
            OR
            (status IN ('pending', 'skipped', 'transaction_deleted')
                AND transaction_id IS NULL AND transaction_occurred_at IS NULL)
        );

CREATE TABLE gmail_source_tombstones (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    gmail_message_id VARCHAR(255) NOT NULL,
    reason VARCHAR(32) NOT NULL CHECK (reason IN ('disconnect_delete', 'transaction_deleted')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, gmail_message_id)
);

-- Generic split-bill relational ownership; allocation behavior is unchanged.
ALTER TABLE bill_participants
    ADD CONSTRAINT uq_bill_participants_id_bill UNIQUE (id, bill_id);
ALTER TABLE bill_items
    ADD CONSTRAINT uq_bill_items_id_bill UNIQUE (id, bill_id);

ALTER TABLE bill_item_claims ADD COLUMN bill_id UUID;
UPDATE bill_item_claims bic
SET bill_id = bp.bill_id
FROM bill_participants bp
WHERE bp.id = bic.participant_id;

ALTER TABLE bill_item_claims
    ALTER COLUMN bill_id SET NOT NULL,
    DROP CONSTRAINT bill_item_claims_participant_id_fkey,
    DROP CONSTRAINT bill_item_claims_bill_item_id_fkey,
    ADD CONSTRAINT fk_bill_item_claims_participant_bill
        FOREIGN KEY (participant_id, bill_id)
        REFERENCES bill_participants (id, bill_id)
        ON DELETE CASCADE,
    ADD CONSTRAINT fk_bill_item_claims_item_bill
        FOREIGN KEY (bill_item_id, bill_id)
        REFERENCES bill_items (id, bill_id)
        ON DELETE CASCADE;

ALTER TABLE payment_qr_profiles
    ADD CONSTRAINT uq_payment_qr_profiles_id_user UNIQUE (id, user_id);

ALTER TABLE bills DROP CONSTRAINT bills_payment_qr_profile_id_fkey;
ALTER TABLE bills
    ADD CONSTRAINT fk_bills_payment_profile_owner
        FOREIGN KEY (payment_qr_profile_id, owner_user_id)
        REFERENCES payment_qr_profiles (id, user_id)
        ON DELETE SET NULL (payment_qr_profile_id);

CREATE UNIQUE INDEX uq_payment_qr_profiles_one_default
    ON payment_qr_profiles (user_id)
    WHERE is_default;

-- Durable manual-create idempotency. Raw keys and request bodies are never stored.
CREATE TABLE financial_idempotency_records (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    operation VARCHAR(64) NOT NULL,
    key_hash CHAR(64) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    state VARCHAR(20) NOT NULL CHECK (state IN ('in_progress', 'completed')),
    response_schema_version SMALLINT,
    response_status SMALLINT,
    response_data JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, operation, key_hash),
    CONSTRAINT financial_idempotency_response_size
        CHECK (response_data IS NULL OR octet_length(response_data::text) <= 16384),
    CONSTRAINT financial_idempotency_completion_check
        CHECK (
            (state = 'in_progress' AND response_schema_version IS NULL
                AND response_status IS NULL AND response_data IS NULL AND completed_at IS NULL)
            OR
            (state = 'completed' AND response_schema_version IS NOT NULL
                AND response_status IS NOT NULL AND response_data IS NOT NULL AND completed_at IS NOT NULL)
        )
);

CREATE INDEX idx_financial_idempotency_expiry
    ON financial_idempotency_records (expires_at);
