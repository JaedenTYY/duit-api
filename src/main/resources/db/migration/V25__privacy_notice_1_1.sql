-- Privacy Notice 1.1: people on a bill can now see who paid it, that person can see who has paid them back, and an
-- owner can add someone by name. Each signed-in person is asked once to read it; earlier confirmations stay.
INSERT INTO legal_documents (document_type, version, language, content_hash, effective_at) VALUES
    ('privacy', '1.1', 'en', 'f3d48ec772b148bc41c868cd5f0a3d856c194e37d3cd36b8d6cd5ca1f8078c37', NOW()),
    ('privacy', '1.1', 'ms', '53f744ab37e7295f5db50a5485fe4f508bd8830c05dc26b87469533be76eb589', NOW());
