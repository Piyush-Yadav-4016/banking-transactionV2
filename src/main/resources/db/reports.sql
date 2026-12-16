-- report: top_accounts
WITH involved AS (
    SELECT source_account_id AS account_id FROM bank_transaction
    WHERE status = 'SUCCESS' AND source_account_id IS NOT NULL
    UNION ALL
    SELECT destination_account_id FROM bank_transaction
    WHERE status = 'SUCCESS' AND destination_account_id IS NOT NULL
)
SELECT account_id, count(*) AS transaction_volume
FROM involved GROUP BY account_id ORDER BY transaction_volume DESC, account_id LIMIT 10;

-- report: failure_reasons
SELECT t.status, f.reason, count(*) AS transaction_count
FROM failed_transaction f JOIN bank_transaction t USING (transaction_id)
GROUP BY t.status, f.reason ORDER BY t.status, transaction_count DESC, f.reason;

-- report: daily_totals
SELECT (completed_at AT TIME ZONE 'UTC')::date AS utc_day, operation,
       count(*) AS transaction_count, sum(amount) AS total_amount
FROM bank_transaction
WHERE status = 'SUCCESS' AND completed_at >= ? AND completed_at < ?
GROUP BY utc_day, operation ORDER BY utc_day, operation;

-- report: above_threshold
WITH involved AS (
    SELECT source_account_id AS account_id FROM bank_transaction
    WHERE status = 'SUCCESS' AND source_account_id IS NOT NULL
    UNION ALL
    SELECT destination_account_id FROM bank_transaction
    WHERE status = 'SUCCESS' AND destination_account_id IS NOT NULL
)
SELECT account_id, count(*) AS transaction_volume
FROM involved GROUP BY account_id HAVING count(*) > ?
ORDER BY transaction_volume DESC, account_id;

-- report: customer_history
WITH customer_accounts AS (
    SELECT account_id FROM account WHERE customer_id = ?
), matching_ids AS (
    SELECT t.transaction_id FROM customer_accounts a
    JOIN bank_transaction t ON t.source_account_id = a.account_id
    UNION
    SELECT t.transaction_id FROM customer_accounts a
    JOIN bank_transaction t ON t.destination_account_id = a.account_id
)
SELECT t.transaction_id, t.operation, t.status, t.amount, t.source_account_id,
       t.destination_account_id, t.created_at, t.completed_at, f.error_category, f.reason
FROM matching_ids m JOIN bank_transaction t USING (transaction_id)
LEFT JOIN failed_transaction f USING (transaction_id)
ORDER BY t.created_at DESC, t.transaction_id;
