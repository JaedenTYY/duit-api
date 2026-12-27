\set ON_ERROR_STOP on

DO $$
DECLARE
    expected record;
    actual_count bigint;
BEGIN
    FOR expected IN
        SELECT * FROM (VALUES
            ('users', 2::bigint),
            ('user_financial_habits', 2::bigint),
            ('transactions', 2::bigint),
            ('insights', 1::bigint),
            ('anomaly_alerts', 1::bigint),
            ('anomaly_transaction_scores', 1::bigint),
            ('receipt_extractions', 1::bigint),
            ('receipt_items', 1::bigint),
            ('payment_qr_profiles', 1::bigint),
            ('bills', 1::bigint),
            ('bill_items', 1::bigint),
            ('bill_participants', 1::bigint),
            ('bill_item_claims', 1::bigint),
            ('anomaly_models', 1::bigint),
            ('statement_uploads', 1::bigint),
            ('statement_rows', 1::bigint),
            ('gmail_connections', 1::bigint),
            ('email_extractions', 1::bigint),
            ('financial_idempotency_records', 1::bigint),
            ('gmail_source_tombstones', 1::bigint),
            ('user_merchant_category_preferences', 2::bigint),
            ('categories', 10::bigint),
            ('merchants', 1::bigint)
        ) AS counts(table_name, expected_count)
    LOOP
        EXECUTE format('SELECT count(*) FROM %I', expected.table_name) INTO actual_count;
        IF actual_count <> expected.expected_count THEN
            RAISE EXCEPTION 'synthetic count mismatch';
        END IF;
    END LOOP;
END $$;

DO $$
BEGIN
    IF (SELECT string_agg(version, ',' ORDER BY installed_rank)
        FROM flyway_schema_history WHERE success) <> '1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30' THEN
        RAISE EXCEPTION 'flyway history mismatch';
    END IF;
    IF (SELECT amount FROM transactions
        WHERE id = '11111111-1111-4111-8111-111111111111'
          AND occurred_at = '2026-01-02T03:04:05Z') <> 12.3400 THEN
        RAISE EXCEPTION 'representative monetary value mismatch';
    END IF;
    IF (SELECT count(*) FROM transactions
        WHERE user_id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa') <> 1 THEN
        RAISE EXCEPTION 'user A isolation mismatch';
    END IF;
    IF (SELECT count(*) FROM transactions
        WHERE user_id = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb') <> 1 THEN
        RAISE EXCEPTION 'user B isolation mismatch';
    END IF;
    IF (SELECT primary_goal FROM user_financial_habits
        WHERE user_id = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa') IS DISTINCT FROM 'SAVE' THEN
        RAISE EXCEPTION 'user A habits mismatch';
    END IF;
    IF (SELECT primary_goal FROM user_financial_habits
        WHERE user_id = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb') IS DISTINCT FROM 'TRACK' THEN
        RAISE EXCEPTION 'user B habits mismatch';
    END IF;
    IF (SELECT count(DISTINCT merchant_id) FROM user_merchant_category_preferences) <> 1 THEN
        RAISE EXCEPTION 'shared merchant mismatch';
    END IF;
    IF (SELECT count(DISTINCT category_id) FROM user_merchant_category_preferences) <> 2 THEN
        RAISE EXCEPTION 'shared category mismatch';
    END IF;
    IF (SELECT version FROM transactions
        WHERE id = '11111111-1111-4111-8111-111111111111'
          AND occurred_at = '2026-01-02T03:04:05Z') <> 0 THEN
        RAISE EXCEPTION 'transaction revision mismatch';
    END IF;
    IF (SELECT count(*) FROM financial_idempotency_records
        WHERE key_hash = repeat('1', 64) AND request_hash = repeat('2', 64)) <> 1 THEN
        RAISE EXCEPTION 'idempotency metadata mismatch';
    END IF;
    IF (SELECT count(*) FROM gmail_source_tombstones
        WHERE gmail_message_id = 'synthetic-deleted-message-id') <> 1 THEN
        RAISE EXCEPTION 'gmail tombstone mismatch';
    END IF;
END $$;
