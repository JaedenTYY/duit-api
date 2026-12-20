-- Phase A4: claim part of a receipt line ("2 of 3 teh tarik").
-- NULL keeps the old meaning: share the line equally with everyone else who shares it.
ALTER TABLE bill_item_claims
    ADD COLUMN quantity NUMERIC(12,4) CHECK (quantity IS NULL OR quantity > 0);
