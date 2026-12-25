-- In ringgit, what each person owes on a split is rounded up to the next 5 sen, the smallest coin in use.
-- total_owed includes the rounding, so total_owed - rounding still adds up to the bill exactly.
ALTER TABLE bill_participants
    ADD COLUMN rounding NUMERIC(12,4) NOT NULL DEFAULT 0
        CHECK (rounding >= 0 AND rounding <= total_owed);

-- Splits still open get the same amounts the API now works out. People already marked as paid keep what they paid.
CREATE TEMPORARY TABLE rounded_shares ON COMMIT DROP AS
SELECT p.id,
       p.expense_id,
       p.linked_user_id,
       p.total_owed,
       CEIL(p.total_owed / 0.05) * 0.05 AS rounded,
       CASE
           WHEN b.paid_by_member_id IS NOT NULL THEN p.group_member_id IS NOT DISTINCT FROM b.paid_by_member_id
           WHEN b.paid_by_participant_id IS NOT NULL THEN p.id = b.paid_by_participant_id
           ELSE p.linked_user_id IS NOT DISTINCT FROM b.owner_user_id
       END AS paid_the_bill
FROM bill_participants p
JOIN bills b ON b.id = p.bill_id
WHERE b.currency = 'MYR'
  AND b.status <> 'closed'
  AND b.allocation_version > 0
  AND NOT p.is_paid
  AND CEIL(p.total_owed / 0.05) * 0.05 <> p.total_owed;

-- A share already in someone's expenses follows, unless they edited it. Whoever paid recorded the whole bill instead.
UPDATE transactions t
SET amount = r.rounded, amount_myr = ROUND(r.rounded * t.fx_rate, 4), version = t.version + 1
FROM rounded_shares r
WHERE t.id = r.expense_id
  AND t.user_id = r.linked_user_id
  AND t.amount = r.total_owed
  AND t.currency = 'MYR'
  AND NOT r.paid_the_bill;

UPDATE bill_participants p
SET total_owed = r.rounded, rounding = r.rounded - r.total_owed
FROM rounded_shares r
WHERE p.id = r.id;
