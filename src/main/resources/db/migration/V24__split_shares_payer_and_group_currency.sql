-- How many shares a line is split into, when the bill's owner says so. NULL: the line's own quantity counts, so
-- 3 teh ais are 3 shares, and a single dish is shared equally by whoever picks it.
ALTER TABLE bill_items
    ADD COLUMN share_count INTEGER,
    ADD CONSTRAINT bill_items_share_count_valid CHECK (share_count BETWEEN 1 AND 100);

ALTER TABLE bills
    -- Who paid an ordinary bill. NULL: its owner. Group bills keep using paid_by_member_id (V16).
    ADD COLUMN paid_by_participant_id UUID,
    -- The payer is asked before their saved QR is shown here: the account that said yes, or TRUE for no.
    -- payment_qr_profile_id stays the owner's own QR (V11.1), so it cannot hold the payer's.
    ADD COLUMN payer_qr_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN payer_qr_declined BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_bills_one_kind_of_payer CHECK (group_id IS NULL OR paid_by_participant_id IS NULL),
    -- Both columns, so a payer can never come from another bill.
    ADD CONSTRAINT fk_bills_paid_by_participant
        FOREIGN KEY (paid_by_participant_id, id) REFERENCES bill_participants (id, bill_id)
        ON DELETE SET NULL (paid_by_participant_id);
-- The foreign key looks this up whenever an account is deleted.
CREATE INDEX idx_bills_payer_qr_user ON bills(payer_qr_user_id) WHERE payer_qr_user_id IS NOT NULL;

-- Ringgit per unit of the group's currency, typed once by the owner to fill in later forms. NULL: not given.
ALTER TABLE split_groups
    ADD COLUMN fx_rate NUMERIC(10,6),
    ADD CONSTRAINT split_groups_fx_rate_valid CHECK (fx_rate > 0);

-- Same rule as V22, with two changes:
--   Someone other than the owner can have paid an ordinary bill too, and then only the owner's share is their spending.
--   amount_myr is what left the owner's account. When someone else paid, that is their share, not the whole bill.
CREATE OR REPLACE VIEW transaction_spending AS
SELECT t.id,
       t.user_id,
       t.occurred_at,
       t.category_id,
       t.merchant_id,
       (CASE WHEN split.someone_else_paid THEN split.personal_amount_myr ELSE t.amount_myr END)::NUMERIC(12,4) AS amount_myr,
       COALESCE(split.personal_amount_myr, t.amount_myr) AS personal_amount_myr
FROM transactions t
LEFT JOIN LATERAL (
    SELECT payer.someone_else_paid,
           ROUND(
               t.amount_myr * GREATEST(0, CASE
                   WHEN payer.someone_else_paid THEN shares.own_owed
                   ELSE b.total_amount - shares.others_owed
               END) / NULLIF(b.total_amount, 0),
               4
           ) AS personal_amount_myr
    FROM bills b
    LEFT JOIN receipt_extractions r ON r.id = b.source_receipt_id
    LEFT JOIN split_group_members own
           ON own.group_id = b.group_id AND own.linked_user_id = b.owner_user_id
    CROSS JOIN LATERAL (
        SELECT b.paid_by_participant_id IS NOT NULL
            OR (b.paid_by_member_id IS NOT NULL AND b.paid_by_member_id IS DISTINCT FROM own.id) AS someone_else_paid
    ) payer
    CROSS JOIN LATERAL (
        SELECT COALESCE(SUM(bp.total_owed) FILTER (
                   WHERE bp.linked_user_id IS DISTINCT FROM b.owner_user_id), 0) AS others_owed,
               COALESCE(SUM(bp.total_owed) FILTER (WHERE bp.linked_user_id = b.owner_user_id), 0) AS own_owed
        FROM bill_participants bp
        WHERE bp.bill_id = b.id
    ) shares
    WHERE b.owner_user_id = t.user_id
      AND b.status <> 'draft'
      AND (b.source_transaction_id = t.id OR r.transaction_id = t.id)
    ORDER BY (b.source_transaction_id = t.id) DESC, b.created_at
    LIMIT 1
) split ON TRUE
WHERE NOT EXISTS (
    SELECT 1 FROM categories c WHERE c.id = t.category_id AND c.name = 'Transfer' AND c.is_system
);
