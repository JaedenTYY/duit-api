-- Money a group's owner says one member has paid another. Settle-up stays worked out on read (V16) and now takes
-- these off what is still owed. An undone payment is deleted. NO ACTION on members: someone with a payment stays.
CREATE TABLE split_group_payments (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    group_id UUID NOT NULL REFERENCES split_groups(id) ON DELETE CASCADE,
    from_member_id UUID NOT NULL,
    to_member_id UUID NOT NULL CHECK (to_member_id <> from_member_id),
    amount NUMERIC(12,4) NOT NULL CHECK (amount > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    FOREIGN KEY (from_member_id, group_id) REFERENCES split_group_members(id, group_id),
    FOREIGN KEY (to_member_id, group_id) REFERENCES split_group_members(id, group_id)
);

CREATE INDEX idx_split_group_payments_group ON split_group_payments(group_id, created_at);
