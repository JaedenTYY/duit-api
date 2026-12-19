-- Phase A2: when you pay a bill that friends share, only your part is your spending.
-- Worked out on read from the split's current claims, so it can never drift from them.
--   You paid (or the split has no group): your share = total - what everyone else claimed.
--     Unclaimed items stay yours until someone claims them.
--   Someone else in the group paid: your share = what you claimed.
-- The split's share is scaled onto the expense's MYR amount, so a split in another currency still works.
CREATE VIEW transaction_spending AS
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
) split ON TRUE;
