\set ON_ERROR_STOP on

INSERT INTO users (id, email, password_hash, full_name, preferred_currency)
VALUES
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'user-a@example.test', '$2a$12$synthetic.not.used.for.authentication.checks', 'Synthetic User A', 'MYR'),
    ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'user-b@example.test', '$2a$12$synthetic.not.used.for.authentication.checks', 'Synthetic User B', 'SGD');

INSERT INTO user_financial_habits (user_id, primary_goal)
VALUES
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'SAVE'),
    ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 'TRACK');

INSERT INTO merchants (id, name, canonical, category_id)
SELECT 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', 'Synthetic Shared Merchant', 'synthetic-shared-merchant', id
FROM categories WHERE name = 'Food & Dining';

INSERT INTO transactions
    (id, user_id, amount, currency, amount_myr, fx_rate, merchant_id, category_id, description, source, occurred_at)
SELECT
    '11111111-1111-4111-8111-111111111111',
    'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
    12.3400, 'MYR', 12.3400, 1.000000,
    'cccccccc-cccc-4ccc-8ccc-cccccccccccc', id,
    'Synthetic User A lunch', 'manual', '2026-01-02T03:04:05Z'
FROM categories WHERE name = 'Food & Dining';

INSERT INTO transactions
    (id, user_id, amount, currency, amount_myr, fx_rate, merchant_id, category_id, description, source, occurred_at)
SELECT
    '22222222-2222-4222-8222-222222222222',
    'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
    56.7800, 'SGD', 189.2600, 3.333333,
    'cccccccc-cccc-4ccc-8ccc-cccccccccccc', id,
    'Synthetic User B ride', 'import', '2026-01-03T04:05:06Z'
FROM categories WHERE name = 'Transport';

INSERT INTO insights (id, user_id, period_start, period_end, content)
VALUES ('12121212-1212-4212-8212-121212121212', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
        '2026-01-01', '2026-01-31', '{"summary":"synthetic-a"}');

INSERT INTO anomaly_alerts
    (id, user_id, transaction_id, transaction_occurred_at, anomaly_score, threshold,
     features, status, title, explanation)
VALUES
    ('33333333-3333-4333-8333-333333333333', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
     '11111111-1111-4111-8111-111111111111', '2026-01-02T03:04:05Z', 0.910000, 0.800000,
     '{"synthetic":true}', 'pending', 'Synthetic anomaly', 'Synthetic restore evidence');

INSERT INTO anomaly_transaction_scores
    (transaction_id, transaction_occurred_at, user_id, algorithm, model_version,
     anomaly_score, threshold, raw_hst_mass_depth_score, cold_start, is_anomaly,
     features, title, explanation, alert_id)
VALUES
    ('11111111-1111-4111-8111-111111111111', '2026-01-02T03:04:05Z',
     'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'hst', 1,
     0.910000, 0.800000, 4.25, false, true, '{"synthetic":true}',
     'Synthetic anomaly', 'Synthetic restore evidence',
     '33333333-3333-4333-8333-333333333333');

INSERT INTO receipt_extractions
    (id, user_id, transaction_id, transaction_occurred_at, image_hash,
     raw_ocr_text, extracted_data, confidence, status)
VALUES
    ('44444444-4444-4444-8444-444444444444', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
     '11111111-1111-4111-8111-111111111111', '2026-01-02T03:04:05Z', repeat('4', 64),
     'SYNTHETIC RECEIPT',
     '{"merchant":"Synthetic Shared Merchant","total":"12.3400"}', 'high', 'confirmed');

INSERT INTO receipt_items
    (id, receipt_extraction_id, transaction_id, transaction_occurred_at,
     name, quantity, unit_price, line_total)
VALUES
    ('45454545-4545-4454-8454-454545454545', '44444444-4444-4444-8444-444444444444',
     '11111111-1111-4111-8111-111111111111', '2026-01-02T03:04:05Z',
     'Synthetic meal', 1.0000, 12.3400, 12.3400);

INSERT INTO payment_qr_profiles
    (id, user_id, provider, display_name, qr_image_url, qr_payload, is_default)
VALUES
    ('55555555-5555-4555-8555-555555555555', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
     'synthetic-bank', 'Synthetic QR', 'https://example.test/synthetic-qr.png', 'synthetic-payload', true);

INSERT INTO bills
    (id, owner_user_id, merchant_name, share_token, status, currency, subtotal,
     tax_amount, service_charge, total_amount, expires_at, payment_qr_profile_id)
VALUES
    ('66666666-6666-4666-8666-666666666666', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
     'Synthetic Shared Merchant', 'synthetic-share-token', 'active', 'MYR',
     12.3400, 0.7404, 1.2340, 14.3144, '2030-01-01T00:00:00Z',
     '55555555-5555-4555-8555-555555555555');

INSERT INTO bill_items (id, bill_id, name, quantity, unit_price, line_total)
VALUES ('67676767-6767-4676-8676-676767676767', '66666666-6666-4666-8666-666666666666',
        'Synthetic shared dish', 1.0000, 12.3400, 12.3400);

INSERT INTO bill_participants
    (id, bill_id, display_name, participant_token, subtotal_share, tax_share,
     service_charge_share, total_owed, is_paid)
VALUES
    ('68686868-6868-4686-8686-686868686868', '66666666-6666-4666-8666-666666666666',
     'Synthetic Participant', 'synthetic-participant-token', 12.3400, 0.7404, 1.2340, 14.3144, false);

INSERT INTO bill_item_claims (id, participant_id, bill_item_id, bill_id, allocated_amount)
VALUES ('69696969-6969-4696-8696-696969696969', '68686868-6868-4686-8686-686868686868',
        '67676767-6767-4676-8676-676767676767',
        '66666666-6666-4666-8666-666666666666', 12.3400);

INSERT INTO anomaly_models (user_id, state)
VALUES ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', '{"schemaVersion":1,"synthetic":true}');

INSERT INTO statement_uploads (id, user_id, file_name, file_hash, status, confirmed_at)
VALUES ('77777777-7777-4777-8777-777777777777', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
        'synthetic-statement.pdf', repeat('a', 64), 'confirmed', '2026-01-04T00:00:00Z');

INSERT INTO statement_rows
    (id, upload_id, row_hash, occurred_at, description, merchant_name, amount,
     currency, direction, suggested_category_id, categorisation_confidence, status,
     transaction_id, transaction_occurred_at, source_row_index, user_id)
SELECT
    '78787878-7878-4787-8787-787878787878', '77777777-7777-4777-8777-777777777777',
    repeat('b', 64), '2026-01-03T04:05:06Z', 'Synthetic statement row',
    'Synthetic Shared Merchant', 56.7800, 'SGD', 'debit', id, 'HIGH', 'imported',
    '22222222-2222-4222-8222-222222222222', '2026-01-03T04:05:06Z', 0,
    'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
FROM categories WHERE name = 'Transport';

INSERT INTO gmail_connections
    (id, user_id, provider_email, encrypted_refresh_token, scopes, status)
VALUES
    ('88888888-8888-4888-8888-888888888888', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
     'synthetic-provider@example.test', 'synthetic-encrypted-token', 'gmail.readonly', 'connected');

INSERT INTO email_extractions
    (id, user_id, gmail_message_id, sender, subject, received_at, merchant_name,
     amount, currency, occurred_at, suggested_category_id, categorisation_confidence,
     status, transaction_id, transaction_occurred_at)
SELECT
    '89898989-8989-4898-8898-898989898989', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
    'synthetic-message-id', 'merchant@example.test', 'Synthetic eReceipt',
    '2026-01-03T04:00:00Z', 'Synthetic Shared Merchant', 56.7800, 'SGD',
    '2026-01-03T04:05:06Z', id, 'HIGH', 'confirmed',
    '22222222-2222-4222-8222-222222222222', '2026-01-03T04:05:06Z'
FROM categories WHERE name = 'Transport';

INSERT INTO financial_idempotency_records
    (user_id, operation, key_hash, request_hash, state, response_schema_version,
     response_status, response_data, created_at, completed_at, expires_at)
VALUES
    ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'transaction.create.v1', repeat('1', 64),
     repeat('2', 64), 'completed', 1, 201,
     '{"transactionId":"11111111-1111-4111-8111-111111111111","occurredAt":"2026-01-02T03:04:05Z"}',
     '2026-01-02T03:04:06Z', '2026-01-02T03:04:06Z', '2030-01-02T03:04:06Z');

INSERT INTO gmail_source_tombstones (user_id, gmail_message_id, reason, created_at)
VALUES ('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 'synthetic-deleted-message-id',
        'disconnect_delete', '2026-01-02T03:04:07Z');

INSERT INTO user_merchant_category_preferences (user_id, merchant_id, category_id, source)
SELECT 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
       'cccccccc-cccc-4ccc-8ccc-cccccccccccc', id, 'TRANSACTION_CREATE'
FROM categories WHERE name = 'Food & Dining';

INSERT INTO user_merchant_category_preferences (user_id, merchant_id, category_id, source)
SELECT 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
       'cccccccc-cccc-4ccc-8ccc-cccccccccccc', id, 'STATEMENT_REVIEW'
FROM categories WHERE name = 'Transport';
