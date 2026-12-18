-- Phase A1: group tabs. A group collects many bills; each bill records which member paid it.
-- Settle-up is derived on read from bill_participants.total_owed, so nothing here stores balances.

CREATE TABLE split_groups (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name VARCHAR(120) NOT NULL CHECK (btrim(name) <> ''),
    share_token VARCHAR(96) NOT NULL UNIQUE,
    status VARCHAR(20) NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'closed')),
    currency CHAR(3) NOT NULL DEFAULT 'MYR',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_split_groups_owner ON split_groups(owner_user_id, created_at DESC);

CREATE TABLE split_group_members (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    group_id UUID NOT NULL REFERENCES split_groups(id) ON DELETE CASCADE,
    display_name VARCHAR(120) NOT NULL CHECK (btrim(display_name) <> ''),
    member_token VARCHAR(96) NOT NULL UNIQUE,
    -- A link, not ownership: the row belongs to the group owner, so deleting this account only unlinks it.
    linked_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    join_key_hash CHAR(64),
    join_request_hash CHAR(64),
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- Lets bills reference (member, group) so a payer can never come from another group.
    CONSTRAINT uq_split_group_members_id_group UNIQUE (id, group_id),
    CONSTRAINT uq_split_group_members_join_key UNIQUE (group_id, join_key_hash)
);

CREATE INDEX idx_split_group_members_group ON split_group_members(group_id, joined_at);
CREATE UNIQUE INDEX uq_split_group_members_user ON split_group_members(group_id, linked_user_id)
    WHERE linked_user_id IS NOT NULL;

ALTER TABLE bills
    ADD COLUMN group_id UUID,
    ADD COLUMN paid_by_member_id UUID,
    ADD CONSTRAINT fk_bills_split_group
        FOREIGN KEY (group_id) REFERENCES split_groups(id) ON DELETE SET NULL,
    ADD CONSTRAINT fk_bills_paid_by_group_member
        FOREIGN KEY (paid_by_member_id, group_id)
        REFERENCES split_group_members(id, group_id)
        ON DELETE SET NULL;

CREATE INDEX idx_bills_group_id ON bills(group_id, created_at) WHERE group_id IS NOT NULL;

ALTER TABLE bill_participants
    ADD COLUMN group_member_id UUID REFERENCES split_group_members(id) ON DELETE SET NULL,
    ADD CONSTRAINT uq_bill_participants_group_member UNIQUE (bill_id, group_member_id);
