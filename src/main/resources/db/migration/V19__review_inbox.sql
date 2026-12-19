-- Phase B: money moved between your own accounts (or to friends) is not spending.
-- The built-in Transfer category marks it, so totals leave those rows out.
CREATE OR REPLACE VIEW transaction_spending AS
SELECT t.id,
       t.user_id,
       t.occurred_at,
       t.category_id,
       t.merchant_id,
       t.amount_myr,
       COALESCE(split.personal_amount_myr, t.amount_myr) AS personal_amount_myr
FROM transactions t
LEFT JOIN LATERAL (
    SELECT ROUND(
               t.amount_myr * GREATEST(0, CASE
                   WHEN b.paid_by_member_id IS NOT NULL AND b.paid_by_member_id IS DISTINCT FROM own.id
                       THEN shares.own_owed
                   ELSE b.total_amount - shares.others_owed
               END) / NULLIF(b.total_amount, 0),
               4
           ) AS personal_amount_myr
    FROM bills b
    LEFT JOIN receipt_extractions r ON r.id = b.source_receipt_id
    LEFT JOIN split_group_members own
           ON own.group_id = b.group_id AND own.linked_user_id = b.owner_user_id
    CROSS JOIN LATERAL (
        SELECT COALESCE(SUM(bp.total_owed) FILTER (
                   WHERE own.id IS NULL OR bp.group_member_id IS DISTINCT FROM own.id), 0) AS others_owed,
               COALESCE(SUM(bp.total_owed) FILTER (WHERE bp.group_member_id = own.id), 0) AS own_owed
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

-- Phase B/C review list: suggestions the user said "no" to, so they are not asked again.
-- Keys name only the user's own transaction ids, e.g. 'duplicate:<id>:<id>' or 'transfer:<id>'.
CREATE TABLE review_dismissals (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    item_key VARCHAR(120) NOT NULL,
    dismissed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, item_key)
);
