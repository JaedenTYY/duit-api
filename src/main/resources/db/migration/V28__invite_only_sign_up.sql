-- Sign-up is a request now: the person confirms their email address, then an approver lets them in.
-- No default: an account made by anything that doesn't know about this waits instead of getting in.
ALTER TABLE users
    ADD COLUMN email_confirmed_at TIMESTAMPTZ,
    ADD COLUMN approved_at TIMESTAMPTZ;

-- Everyone who already has an account keeps it. Their address was never checked, so that stays empty.
UPDATE users SET approved_at = NOW();

-- Privacy Notice 1.3: the person who runs Duit now sees who asks to join, and addresses are confirmed by email.
INSERT INTO legal_documents (document_type, version, language, content_hash, effective_at) VALUES
    ('privacy', '1.3', 'en', 'd8e49dd949e2e5d09f89a5520ae3c92f22af5d24d506b5e8bfbbd495584cb19b', NOW()),
    ('privacy', '1.3', 'ms', '967b3fa9fa146c2072635d9c870e157cda7e26f559ffa751ba21a09e6ac1a91f', NOW());
