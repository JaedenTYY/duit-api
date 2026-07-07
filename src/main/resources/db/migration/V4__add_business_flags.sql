-- Add business and tax flags to transactions for freelancers
ALTER TABLE transactions 
ADD COLUMN is_business BOOLEAN DEFAULT FALSE,
ADD COLUMN business_purpose TEXT;
