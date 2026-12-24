-- Published Terms and Privacy Notice versions. The wording lives in resources/legal/<type>-<version>.<language>.md;
-- content_hash is its SHA-256, so a published version cannot change without the API noticing.
CREATE TABLE legal_documents (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    document_type VARCHAR(16) NOT NULL CHECK (document_type IN ('terms', 'privacy')),
    version VARCHAR(16) NOT NULL,
    language VARCHAR(2) NOT NULL CHECK (language IN ('en', 'ms')),
    content_hash CHAR(64) NOT NULL,
    effective_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (document_type, version, language)
);

-- Agreeing to the Terms and acknowledging the Privacy Notice are different acts, so they are separate rows.
CREATE TABLE user_legal_acceptances (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    document_id UUID NOT NULL REFERENCES legal_documents(id),
    acceptance_type VARCHAR(16) NOT NULL CHECK (acceptance_type IN ('accepted', 'acknowledged')),
    accepted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, document_id)
);

-- One row per change of mind. The newest row for a purpose is the current answer; no row means no permission.
CREATE TABLE user_consent_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    processing_purpose VARCHAR(32) NOT NULL CHECK (processing_purpose IN
        ('receipt_scan', 'statement_import', 'gmail_import', 'weekly_insight', 'drive_storage')),
    action VARCHAR(16) NOT NULL CHECK (action IN ('granted', 'withdrawn')),
    policy_version VARCHAR(16) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_user_consent_events_latest ON user_consent_events (user_id, processing_purpose, id DESC);

CREATE FUNCTION reject_history_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = 'integrity_constraint_violation';
END;
$$;

CREATE TRIGGER legal_documents_immutable BEFORE UPDATE OR DELETE ON legal_documents
    FOR EACH ROW EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER user_legal_acceptances_no_update BEFORE UPDATE ON user_legal_acceptances
    FOR EACH ROW EXECUTE FUNCTION reject_history_change();
CREATE TRIGGER user_consent_events_no_update BEFORE UPDATE ON user_consent_events
    FOR EACH ROW EXECUTE FUNCTION reject_history_change();

-- Rows may leave only with their account: by the time the cascade reaches them, the user is already gone.
CREATE FUNCTION reject_history_delete() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM users WHERE id = OLD.user_id) THEN
        RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN OLD;
END;
$$;

CREATE TRIGGER user_legal_acceptances_no_delete BEFORE DELETE ON user_legal_acceptances
    FOR EACH ROW EXECUTE FUNCTION reject_history_delete();
CREATE TRIGGER user_consent_events_no_delete BEFORE DELETE ON user_consent_events
    FOR EACH ROW EXECUTE FUNCTION reject_history_delete();

-- Version 1.0 takes effect when it is published here. Existing accounts get no rows: they are asked instead.
INSERT INTO legal_documents (document_type, version, language, content_hash, effective_at) VALUES
    ('terms', '1.0', 'en', '11e853b489a5b7efa87c938f892eae78a47d953a8cad767161e3dc798da7be68', NOW()),
    ('terms', '1.0', 'ms', 'ddd6bff42660c049815aadf30c26ec2a0545ecee4e57ce7b985dc78762cd5b43', NOW()),
    ('privacy', '1.0', 'en', '6dbabae2bbf39a16f5b1d424618578be889d2637a62c172dbc4b7b12db80408f', NOW()),
    ('privacy', '1.0', 'ms', '33faa8a3d8fedef16f38b9a6347b69d1d066819b48d1d575763120767257ef92', NOW());
