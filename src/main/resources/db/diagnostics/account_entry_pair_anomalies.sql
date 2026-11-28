SELECT HEX(e.tran_uuid) AS uuid_hex,
       COUNT(*) AS row_count,
       SUM(CAST(e.tran_type AS BINARY) = 'DEBIT' AND e.tran_amount < 0) AS valid_debits,
       SUM(CAST(e.tran_type AS BINARY) = 'CREDIT' AND e.tran_amount > 0) AS valid_credits,
       SUM(e.tran_amount) AS net_amount,
       COUNT(DISTINCT e.account_no) AS account_count,
       COUNT(DISTINCT e.tran_date) AS date_count,
       SUM(a.account_no IS NULL OR a.customer_no <> e.customer_no) AS owner_mismatches
FROM account_entries e
LEFT JOIN accounts a ON a.account_no = e.account_no
GROUP BY e.tran_uuid
HAVING row_count <> 2 OR valid_debits <> 1 OR valid_credits <> 1
    OR net_amount <> 0 OR account_count <> 2 OR date_count <> 1 OR owner_mismatches <> 0
