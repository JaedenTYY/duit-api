-- Phase 2 Item 3: split-bill conservation, retry identity and settlement snapshots.
-- Production rollout is gated by the read-only split-bill preflight documented in
-- docs/SPLIT_BILL_CORRECTNESS.md. V1-V11 and V11.1 are intentionally unchanged.

ALTER TABLE bills
    ADD COLUMN allocation_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE bills
    ADD CONSTRAINT bills_allocation_version_non_negative
        CHECK (allocation_version >= 0),
    ADD CONSTRAINT bills_amounts_non_negative
        CHECK (subtotal >= 0 AND tax_amount >= 0 AND service_charge >= 0 AND total_amount >= 0);

ALTER TABLE bill_items
    ADD CONSTRAINT bill_items_financial_values_valid
        CHECK (quantity > 0 AND unit_price >= 0 AND line_total >= 0);

ALTER TABLE bill_participants
    ADD COLUMN paid_at TIMESTAMPTZ,
    ADD COLUMN paid_amount NUMERIC(12,4),
    ADD COLUMN paid_allocation_version BIGINT,
    ADD COLUMN join_key_hash CHAR(64),
    ADD COLUMN join_request_hash CHAR(64);

ALTER TABLE bill_participants
    ADD CONSTRAINT bill_participants_shares_non_negative
        CHECK (
            subtotal_share >= 0
            AND tax_share >= 0
            AND service_charge_share >= 0
            AND total_owed >= 0
        ),
    ADD CONSTRAINT bill_participants_paid_metadata_consistent
        CHECK (
            (
                is_paid = FALSE
                AND paid_at IS NULL
                AND paid_amount IS NULL
                AND paid_allocation_version IS NULL
            )
            OR
            (
                is_paid = TRUE
                AND paid_at IS NOT NULL
                AND paid_amount IS NOT NULL
                AND paid_amount > 0
                AND paid_amount = total_owed
                AND paid_allocation_version IS NOT NULL
                AND paid_allocation_version >= 0
            )
        ),
    ADD CONSTRAINT bill_participants_join_hashes_consistent
        CHECK (
            (
                join_key_hash IS NULL
                AND join_request_hash IS NULL
            )
            OR
            (
                join_key_hash IS NOT NULL
                AND join_request_hash IS NOT NULL
                AND
                join_key_hash ~ '^[0-9a-f]{64}$'
                AND join_request_hash ~ '^[0-9a-f]{64}$'
            )
        );

CREATE UNIQUE INDEX uq_bill_participants_join_key
    ON bill_participants (bill_id, join_key_hash)
    WHERE join_key_hash IS NOT NULL;

ALTER TABLE bill_item_claims
    ADD CONSTRAINT bill_item_claims_allocated_amount_non_negative
        CHECK (allocated_amount >= 0);
