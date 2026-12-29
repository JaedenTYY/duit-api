# Split-bill correctness model

Phase 2 Item 3 defines split-bill correctness for Duit. Duit does not process
payments; `isPaid` means the owner observed an external settlement for the
participant's current allocation.

## Payable precision

Split allocation uses `SupportedCurrency.displayScale` from
`FinancialDecimalPolicy`:

- most currencies, including MYR, SGD, USD and THB: 2 payable decimal places;
- IDR, JPY, KRW, VND and others without smaller coins in use: 0;
- BHD, IQD, JOD, KWD, LYD, OMR and TND: 3.

Amounts remain persisted as PostgreSQL `NUMERIC(12,4)`. Allocation converts a
validated stored amount to integer payable units once at the allocation
boundary, applies deterministic integer allocation, then writes payable-unit
results padded to scale 4.

## Allocation invariants

The pure `BillAllocationCalculator` receives one immutable bill snapshot:
bill financials, items, participants and claims. It does not read the database,
use the clock, generate IDs or depend on collection iteration order.

For every result:

- item claim allocations plus unallocated item value equal the item amount;
- participant subtotal plus unallocated subtotal equals bill subtotal;
- participant tax plus unallocated tax equals bill tax;
- participant service charge plus unallocated service equals bill service;
- participant total owed, before rounding, plus unallocated total equals bill grand
  total.

There is no tolerance or epsilon.

## Rounding up to 5 sen (V27)

In ringgit, what each person owes is rounded up to the next 5 sen, because there is no
smaller coin. `total_owed` includes it and `rounding` says how much it added, so
`total_owed - rounding` still adds up to the bill exactly. Whoever paid gets the extra,
at most 4 sen per person. Other currencies are not rounded.

Rounding is the last step and never changes anyone else's share. Someone marked as paid
keeps the rounding they paid. V27 rounds the splits that were still open; closed splits
and people already marked as paid keep their old amounts.

People marked as paid are fixed points. Their stored line amounts, subtotal, tax,
service and total come off first, and everyone else shares what is left by what they
had. Without that, the leftover sen could move onto someone who already paid: with 14
people and three of them paid, 27% of other people's taps were refused for that reason.

Receipt differences are neutral reconciliation values:

- `lineAdjustment = subtotal - sum(items)`;
- `totalAdjustment = total + discount - subtotal - tax - service`.

Duit does not label those values as discounts, tips, promotions or rounding
unless a source explicitly provides that semantic meaning.

## Discount on the whole bill (V21)

`bills.discount_amount` is money taken off after tax and service when the payer
settles, such as a Grab Dine Out discount. The owner enters it, because it is
usually applied in the payment app and so is not on the restaurant's receipt.

- `total_amount` is always what was paid; `total_amount + discount_amount` is
  the total before the discount. Setting a discount replaces the earlier one.
- Everyone's share drops in proportion to what they had, including the
  unclaimed part. `discountShare` shows each person's part.
- It is stored as an amount, not a percentage: Grab offers can have a cap and
  can stack, so only the amount taken off is certain.
- A recorded expense linked to the bill follows the new total, unless its
  amount no longer matched the bill.
- A discount belongs to everyone, so it returns
  `ERR_BILL_PAID_ALLOCATION_CONFLICT_409` while anyone is marked paid.

A discount already printed on the receipt is inside the receipt's own total and
stays part of `totalAdjustment`.

## Claim semantics

There are two kinds of line:

- **A single dish** (quantity 1, no `share_count`): everyone who picks it splits it
  equally. A claim has no quantity, and the dish always has room for one more.
- **A line counted in shares**: 3 teh ais are 3 shares (V18), or the owner
  or someone who has it sets another number with `share_count` (V24). Each claim takes a number of them and is
  charged for those: 2 of 4 shares is half the line. Shares nobody took stay
  unallocated.

Setting a `share_count` turns the equal claims already on that line into one share
each. If there are fewer shares than people already have, the edit is refused with
`ERR_BILL_ITEM_TAKEN_409` and nothing is saved.

An item is `taken` when nobody else can pick it: every share is claimed, or people
marked as paid had all of it.

## One tap is one save

`PATCH /guest/bills/{shareToken}/picks` takes one item and how many shares of it this
person has now; 0 puts it back. It answers with the items as they are and what the
person owes, so the page has nothing to work out and there is no save button.

The first version sent a person's whole selection with the bill version it was based
on, and refused it if anyone had saved in between. With 14 friends at one table, half
of the saves were refused (10 of 20 on 25 December 2026). Naming one person and one
item removes the conflict: two people can only compete for the same last share, and
then the second one is told it is taken. Sending the same tap twice changes nothing.

The same request can carry `shareCount`, so a friend can say "we split this three ways"
without waiting for the owner. Only someone who has the item can set it, and never to
fewer shares than people already have (`ERR_BILL_ITEM_TAKEN_409`) or on an item someone
marked as paid had. Shares nobody took stay unallocated and the owner sees them.

`GET /guest/bills/{shareToken}/picks` answers the same for a page that is already open,
and `GET /guest/bills/{shareToken}/events` tells it when to ask. An event says only
that something changed, never what or who.

The owner is not automatically a participant and does not absorb unallocated
balances. Unallocated value remains explicit.

## Duit users on a bill (V22)

`bill_participants.linked_user_id` says a person on the bill is a Duit user. The
owner gets a row the first time they pick their own items, so a dish they share
with a friend is halved. That row is theirs, so it is never marked paid.

`POST /bills/shared/{shareToken}/expense` puts a signed-in person's part in their
own expenses, and can be repeated safely:

- Whoever paid (the owner, or the owner as a group's payer) gets the whole bill as
  the expense. `transaction_spending` counts only their part as spending. A
  receipt still waiting for review is confirmed, so it cannot be added twice.
- Anyone else gets their share. It follows later changes to the split until they
  edit the expense, and goes away if they give up all their items.
- `POST /split-groups/shared/{shareToken}/join` returns the same member to someone
  already in the group, including its owner, so logging in never adds them twice.
- Deleting the account or the expense only unlinks the row; the bill is unchanged.

## Item edits, added people and who paid (V24)

`PATCH /bills/{id}/items` saves the owner's edits to several lines at once: name,
price, number of shares, and who has how many. `shares` names only the people whose
part changes; 0 takes someone off, and everyone else keeps theirs. Either all of it is
saved or none of it.

- The owner can always add one more person: when people have more shares than the line,
  it is split into that many. Taking that person off a full line undoes it, so a wrong
  tap is one tap to fix.
- `POST /bills/{id}/items` adds a line the scan missed, and `DELETE
  /bills/{id}/items/{itemId}` removes one with everyone's picks of it. A split keeps at
  least one line.

- A new price moves the subtotal and total by the same amount. If the lines did
  not add up to the printed amounts before, the edit is fixing a misread line, so
  the printed amounts stay. Up to 5 of the smallest coin counts as cash rounding.
- A recorded expense linked to the bill follows the new total, as with a discount.

`POST /bills/{id}/participants` adds someone by name, so the owner can pick for a
friend without a phone. They can be removed again unless they paid the bill or are
marked paid. Their access token is never handed out, so if they open the link later
they join as a second person.

`PATCH /bills/{id}/payer` says who paid the whole bill (`paid_by_participant_id`,
`NULL` for the owner). Everyone else then owes that person.

- It is refused with `ERR_BILL_PAID_ALLOCATION_CONFLICT_409` while anyone is marked
  paid, because "paid" means paid back to the earlier payer.
- The payer's saved QR belongs to them, so it is shown only after they say yes
  through `POST /bills/shared/{shareToken}/payer-qr`, and only to people who have
  joined the bill. They can stop showing it, and choosing another payer clears the
  answer.
- A payer without an account cannot be asked, so the owner can add that friend's QR
  with `PUT /bills/{id}/payer-qr` (V26). It belongs to that split only: people who
  joined it can see it, it is deleted when another payer is chosen, when the payer
  answers for themselves from an account, or within the hour after the guest link ends.
  Duit stores and shows the picture and never makes or reads a payment code.
- Only the bill's owner marks people paid.
- When someone else paid, the owner's own spending is their share, and
  `transaction_spending.amount_myr` counts that share, not the whole bill.

## Concurrency and retry

Every state-changing bill mutation locks the `bills` row first:

- guest join;
- a guest's tap on one item;
- owner paid/unpaid toggle;
- owner payment QR assignment;
- owner discount and item edits;
- adding or removing someone by name;
- choosing who paid, their QR, and the payer's answer about it.

An edit that can move the recorded expense locks in the order receipt, expense,
bill, which is the order creating a split uses.

The service then validates status and expiry, calculates one complete allocation,
saves the rows that changed, increments `bills.allocation_version` once when the
logical state changes, and commits. The lock is held for a few milliseconds, so people
tapping at the same moment wait for each other instead of being refused.

Guest join requires `Idempotency-Key`. The raw key is never stored. The
participant row stores SHA-256 hashes for `(bill_id, key)` and the canonical
join request. Repeating the same key and same display-name semantics returns
the same participant token. Reusing the same key for a different canonical name
returns `ERR_BILL_JOIN_IDEMPOTENCY_CONFLICT_409`.

No request sends the version back. Each one names exactly what it changes, so an old
page cannot undo someone else's change by accident. The version only tells a page which
of two answers is newer. The one place where the owner acts on an amount they saw is
marking someone as paid: `amount` must still be what that person owes, or the request
returns `ERR_BILL_STALE_409`.

## Paid snapshot

New paid rows store:

- `paid_at`;
- `paid_amount`;
- `paid_allocation_version`.

Paid participants keep exactly these amounts while everyone else goes on picking, as
described under allocation invariants. `ERR_BILL_PAID_ALLOCATION_CONFLICT_409` is
returned only when a change is about them:

- picking or putting back an item for someone marked as paid;
- the price, number of shares or removal of an item they had, or adding someone to an
  item they paid for in full;
- a new price on a bill whose printed amounts never matched its lines, because that
  difference is spread over everyone;
- a discount, or another payer.

Legacy `allocation_version = 0` bills are not mass-reallocated by migration. A
legacy paid row without reliable paid snapshot metadata must be explicitly
reconciled or marked unpaid before an allocation-changing mutation can proceed.
Duit does not invent historical `paid_at` or `paid_amount` values.

## Expiry and closure

Guest join and selection check expiry after acquiring the bill row lock using
database transaction time. `expires_at <= CURRENT_TIMESTAMP` returns
`ERR_BILL_EXPIRED_410`.

The expiry date stops friends, not the owner. After it, the owner can still pick
their own items, edit the split, mark people paid, and renew the link, including for
a bill in a group. `status = closed` blocks mutations. Item 3 does not add automatic
bill closure.

## Group tabs (V16)

A split group collects several bills, and each bill records which member paid it
(`bills.paid_by_member_id`). Each bill keeps its own items, claims and
`allocation_version`; the group adds no allocation state of its own.

- Every group member gets one `bill_participants` row per group bill
  (`group_member_id`). Members join once through the group link; the plain
  bill join route refuses group bills.
- The owner can add members by name, and remove them again unless they paid a bill
  (V24).
- A group has one currency, and only bills in that currency fit in it. The owner can
  change it until the first bill is added. `split_groups.fx_rate` keeps the ringgit
  rate the owner typed, to fill in the later forms (V24).
- The payer must belong to the same group. A composite foreign key
  `(paid_by_member_id, group_id) -> split_group_members(id, group_id)` enforces it.
- Settle-up is computed on read, never stored: a member's net is what others
  claimed on bills they paid minus what they claimed themselves. Unclaimed value
  is credited to nobody, so nets always sum to exactly zero and the unclaimed
  total is reported separately.
- Rounding up to 5 sen goes to whoever paid, so a member's `owed` leaves it out on
  bills they paid (never below zero). `paid - owed` is then exactly what they are
  still owed, and `owed` is what reaches their own spending.
- The owner records a payment between two members in `split_group_payments` (V30),
  on an open or closed group. It must match a transfer the group suggests at that
  moment, checked under the group's row lock, so tapping twice records it once.
  Nets take payments off, and undoing a payment deletes its row. If a share changes
  later, the difference comes back as a new transfer.
- `POST /split-groups/shared/{shareToken}/expenses` adds every share the signed-in
  member has not recorded yet to their own expenses, in one transaction.
- `POST /bills/from-reviewed-receipt` takes an optional `groupId`: the split and its
  place in the group are saved in the same transaction.
- `GET /split-groups/{id}/events` and `GET /guest/split-groups/{shareToken}/events`
  say when the group or any of its bills changes.
- Transfers come from greedy matching (largest debtor pays largest creditor),
  which needs at most `members - 1` transfers.
- Lock order is group, receipt, expense, then bill, in every group mutation.
- Closing a group moves its active bills to `closed`, which freezes claims
  through the existing bill status checks; reopening moves them back.
- Owner mark-paid is refused on group bills: payments are recorded on the group.

## Read-only preflight before production migration

Run these checks against the target before applying V11.2. Do not mutate data.

```sql
SELECT 'duplicate_participant_item_claims' AS check_name, count(*) AS violations
FROM (
  SELECT participant_id, bill_item_id
  FROM bill_item_claims
  GROUP BY participant_id, bill_item_id
  HAVING count(*) > 1
) s;

SELECT 'cross_bill_claims' AS check_name, count(*) AS violations
FROM bill_item_claims c
JOIN bill_participants p ON p.id = c.participant_id
JOIN bill_items i ON i.id = c.bill_item_id
WHERE p.bill_id <> i.bill_id;

SELECT 'negative_claim_allocations' AS check_name, count(*) AS violations
FROM bill_item_claims
WHERE allocated_amount < 0;

SELECT 'negative_participant_shares' AS check_name, count(*) AS violations
FROM bill_participants
WHERE subtotal_share < 0
   OR tax_share < 0
   OR service_charge_share < 0
   OR total_owed < 0;

SELECT 'multiple_default_qr_profiles' AS check_name, count(*) AS violations
FROM (
  SELECT user_id
  FROM payment_qr_profiles
  WHERE is_default
  GROUP BY user_id
  HAVING count(*) > 1
) s;

SELECT 'bill_component_mismatches' AS check_name, count(*) AS rows_to_review
FROM bills
WHERE subtotal + tax_amount + service_charge - discount_amount <> total_amount;

SELECT 'item_subtotal_mismatches' AS check_name, count(*) AS rows_to_review
FROM bills b
LEFT JOIN bill_items i ON i.bill_id = b.id
GROUP BY b.id
HAVING COALESCE(sum(i.line_total), 0) <> b.subtotal;

SELECT 'claim_sums_exceed_item_values' AS check_name, count(*) AS violations
FROM bill_items i
JOIN bill_item_claims c ON c.bill_item_id = i.id
GROUP BY i.id, i.line_total
HAVING sum(c.allocated_amount) > i.line_total;

SELECT 'existing_paid_participants' AS check_name, count(*) AS rows_requiring_operator_decision
FROM bill_participants
WHERE is_paid;

SELECT 'invalid_bill_statuses' AS check_name, count(*) AS violations
FROM bills
WHERE status NOT IN ('draft', 'active', 'expired', 'closed');

SELECT 'invalid_financial_ranges' AS check_name, count(*) AS violations
FROM bills b
WHERE b.subtotal < 0
   OR b.tax_amount < 0
   OR b.service_charge < 0
   OR b.total_amount < 0
   OR EXISTS (
      SELECT 1 FROM bill_items i
      WHERE i.bill_id = b.id
        AND (i.quantity <= 0 OR i.unit_price < 0 OR i.line_total < 0)
   );
```

Any definite corruption or historical paid participant rows require explicit
operator review before production migration. Clean synthetic development
databases may proceed.
