\set ON_ERROR_STOP on
BEGIN TRANSACTION READ ONLY;

WITH
duplicate_transaction_uuids AS (
  SELECT id FROM transactions GROUP BY id HAVING count(*) > 1
),
orphan_receipt_links AS (
  SELECT r.id FROM receipt_extractions r LEFT JOIN transactions t ON t.id = r.transaction_id
  WHERE r.transaction_id IS NOT NULL AND t.id IS NULL
),
orphan_statement_links AS (
  SELECT sr.id FROM statement_rows sr LEFT JOIN transactions t ON t.id = sr.transaction_id
  WHERE sr.transaction_id IS NOT NULL AND t.id IS NULL
),
orphan_gmail_links AS (
  SELECT e.id FROM email_extractions e LEFT JOIN transactions t ON t.id = e.transaction_id
  WHERE e.transaction_id IS NOT NULL AND t.id IS NULL
),
cross_owner_receipt_links AS (
  SELECT r.id FROM receipt_extractions r JOIN transactions t ON t.id = r.transaction_id
  WHERE r.user_id <> t.user_id
),
cross_owner_statement_links AS (
  SELECT sr.id FROM statement_rows sr
  JOIN statement_uploads su ON su.id = sr.upload_id JOIN transactions t ON t.id = sr.transaction_id
  WHERE su.user_id <> t.user_id
),
cross_owner_gmail_links AS (
  SELECT e.id FROM email_extractions e JOIN transactions t ON t.id = e.transaction_id
  WHERE e.user_id <> t.user_id
),
receipt_status_link_mismatches AS (
  SELECT id FROM receipt_extractions
  WHERE (status = 'confirmed' AND transaction_id IS NULL) OR (status <> 'confirmed' AND transaction_id IS NOT NULL)
),
statement_status_link_mismatches AS (
  SELECT id FROM statement_rows
  WHERE (status = 'imported' AND transaction_id IS NULL) OR (status <> 'imported' AND transaction_id IS NOT NULL)
),
gmail_status_link_mismatches AS (
  SELECT id FROM email_extractions
  WHERE (status = 'confirmed' AND transaction_id IS NULL) OR (status <> 'confirmed' AND transaction_id IS NOT NULL)
),
confirmed_uploads_with_pending_rows AS (
  SELECT su.id FROM statement_uploads su JOIN statement_rows sr ON sr.upload_id = su.id
  WHERE su.status = 'confirmed' AND sr.status = 'pending' GROUP BY su.id
),
duplicate_statement_row_hashes AS (
  SELECT upload_id, row_hash FROM statement_rows GROUP BY upload_id, row_hash HAVING count(*) > 1
),
cross_bill_claims AS (
  SELECT bic.id FROM bill_item_claims bic
  JOIN bill_participants bp ON bp.id = bic.participant_id JOIN bill_items bi ON bi.id = bic.bill_item_id
  WHERE bp.bill_id <> bi.bill_id
),
cross_owner_bill_profiles AS (
  SELECT b.id FROM bills b JOIN payment_qr_profiles p ON p.id = b.payment_qr_profile_id
  WHERE b.owner_user_id <> p.user_id
),
multiple_default_profiles AS (
  SELECT user_id FROM payment_qr_profiles WHERE is_default GROUP BY user_id HAVING count(*) > 1
),
orphan_anomaly_alerts AS (
  SELECT a.id FROM anomaly_alerts a LEFT JOIN transactions t ON t.id = a.transaction_id AND t.user_id = a.user_id
  WHERE t.id IS NULL
),
source_links AS (
  SELECT transaction_id FROM receipt_extractions WHERE transaction_id IS NOT NULL
  UNION ALL SELECT transaction_id FROM statement_rows WHERE transaction_id IS NOT NULL
  UNION ALL SELECT transaction_id FROM email_extractions WHERE transaction_id IS NOT NULL
),
transactions_with_multiple_sources AS (
  SELECT transaction_id FROM source_links GROUP BY transaction_id HAVING count(*) > 1
)
SELECT jsonb_build_object(
  'schema', 'duit-item2-preflight-v1',
  'flyway_history', (SELECT jsonb_agg(version ORDER BY installed_rank) FROM flyway_schema_history WHERE success),
  'counts', jsonb_build_object(
    'duplicate_transaction_uuids', (SELECT count(*) FROM duplicate_transaction_uuids),
    'orphan_receipt_links', (SELECT count(*) FROM orphan_receipt_links),
    'orphan_statement_links', (SELECT count(*) FROM orphan_statement_links),
    'orphan_gmail_links', (SELECT count(*) FROM orphan_gmail_links),
    'cross_owner_receipt_links', (SELECT count(*) FROM cross_owner_receipt_links),
    'cross_owner_statement_links', (SELECT count(*) FROM cross_owner_statement_links),
    'cross_owner_gmail_links', (SELECT count(*) FROM cross_owner_gmail_links),
    'receipt_status_link_mismatches', (SELECT count(*) FROM receipt_status_link_mismatches),
    'statement_status_link_mismatches', (SELECT count(*) FROM statement_status_link_mismatches),
    'gmail_status_link_mismatches', (SELECT count(*) FROM gmail_status_link_mismatches),
    'confirmed_uploads_with_pending_rows', (SELECT count(*) FROM confirmed_uploads_with_pending_rows),
    'duplicate_statement_row_hashes', (SELECT count(*) FROM duplicate_statement_row_hashes),
    'cross_bill_claims', (SELECT count(*) FROM cross_bill_claims),
    'cross_owner_bill_profiles', (SELECT count(*) FROM cross_owner_bill_profiles),
    'multiple_default_profiles', (SELECT count(*) FROM multiple_default_profiles),
    'orphan_anomaly_alerts', (SELECT count(*) FROM orphan_anomaly_alerts),
    'transactions_with_multiple_sources', (SELECT count(*) FROM transactions_with_multiple_sources)
  )
);

ROLLBACK;
