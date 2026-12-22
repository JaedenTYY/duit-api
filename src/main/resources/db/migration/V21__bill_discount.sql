-- Money taken off the whole bill after tax and service, such as a Grab Dine Out discount.
-- bills.total_amount stays what was actually paid, so shares, settle-up and spending need no change;
-- total_amount + discount_amount is the total before the discount.
ALTER TABLE bills
    ADD COLUMN discount_amount NUMERIC(12,4) NOT NULL DEFAULT 0,
    ADD CONSTRAINT bills_discount_non_negative CHECK (discount_amount >= 0);
