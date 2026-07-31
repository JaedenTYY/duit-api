ALTER TABLE users
    ADD COLUMN avatar_url TEXT;

ALTER TABLE payment_qr_profiles
    ADD COLUMN payment_link_url TEXT;
