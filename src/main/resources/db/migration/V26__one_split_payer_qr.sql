-- The payment QR of someone who paid a split but has no Duit account. The split's owner adds it, for that split only.
-- It has its own table so that picking an item never reads or rewrites the picture.
CREATE TABLE bill_payer_qrs (
    bill_id        UUID PRIMARY KEY,
    participant_id UUID NOT NULL,
    qr_image_url   TEXT NOT NULL CHECK (qr_image_url LIKE 'data:image/%' AND LENGTH(qr_image_url) <= 200000),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- Both columns, so a QR can never be shown for someone on another bill.
    CONSTRAINT fk_bill_payer_qrs_participant
        FOREIGN KEY (participant_id, bill_id) REFERENCES bill_participants (id, bill_id) ON DELETE CASCADE
);

-- Privacy Notice 1.2 says who can add that QR, who sees it and when it is deleted. Each signed-in person is asked once
-- to read it; earlier confirmations stay.
INSERT INTO legal_documents (document_type, version, language, content_hash, effective_at) VALUES
    ('privacy', '1.2', 'en', '1a8e00503e5c74453606baef67b6959357319520627adbf7ce50a50aa865b4e9', NOW()),
    ('privacy', '1.2', 'ms', 'cacb28d29b2e3b6fcac2b6e360a444b919eb39dae7797fdb9d8f71bc5614a799', NOW());
