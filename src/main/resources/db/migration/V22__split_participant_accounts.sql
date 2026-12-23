-- A person on a split can be a Duit user: the bill's owner picking their own items,
-- or a guest who signed in. Their share can then be recorded as their own expense.
ALTER TABLE bill_participants
    -- A link, not ownership: the row belongs to the bill, so deleting this account only unlinks it.
    ADD COLUMN linked_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN expense_id UUID,
    ADD COLUMN expense_occurred_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_bill_participants_expense_pair
        CHECK ((expense_id IS NULL) = (expense_occurred_at IS NULL)),
    ADD CONSTRAINT fk_bill_participants_expense
        FOREIGN KEY (expense_id, expense_occurred_at, linked_user_id)
        REFERENCES transactions (id, occurred_at, user_id)
        ON UPDATE CASCADE
        ON DELETE SET NULL (expense_id, expense_occurred_at);

CREATE UNIQUE INDEX uq_bill_participants_user ON bill_participants(bill_id, linked_user_id)
    WHERE linked_user_id IS NOT NULL;
-- The foreign key looks this up whenever an expense is deleted.
CREATE INDEX idx_bill_participants_expense ON bill_participants(expense_id) WHERE expense_id IS NOT NULL;

-- Group owners were already on their group's bills; say so on the bill itself.
UPDATE bill_participants p
SET linked_user_id = m.linked_user_id
FROM split_group_members m
WHERE m.id = p.group_member_id AND m.linked_user_id IS NOT NULL;

-- Same rule as V19, but "everyone else" now means everyone who is not the owner's own row,
-- so an owner who picks items on a split outside a group is not counted as a friend who owes them.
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
