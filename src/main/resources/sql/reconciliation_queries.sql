-- =====================================================================
-- Ledger reconciliation & anomaly detection queries (PostgreSQL 16)
--
-- Conventions
--   * Balance convention: balance = SUM(CREDIT) - SUM(DEBIT) per account.
--   * "Posted" transactions = status IN ('POSTED','REVERSED') (a reversed
--     transaction keeps its entries; its REVERSAL transaction offsets them).
--   * Every query is read-only and can be run as-is with psql, e.g.
--       psql -h localhost -U ledger -d ledger -f reconciliation_queries.sql
-- =====================================================================


-- ---------------------------------------------------------------------
-- 1a. DOUBLE-ENTRY INTEGRITY: transactions whose debits <> credits.
--     Expected result: ZERO rows.
-- ---------------------------------------------------------------------
WITH tx_totals AS (
    SELECT t.id        AS transaction_id,
           t.currency,
           t.status,
           COUNT(*)    AS leg_count,
           SUM(CASE WHEN e.entry_side = 'DEBIT'  THEN e.amount ELSE 0 END) AS total_debits,
           SUM(CASE WHEN e.entry_side = 'CREDIT' THEN e.amount ELSE 0 END) AS total_credits
      FROM ledger_transactions t
      JOIN ledger_entries e ON e.transaction_id = t.id
     WHERE t.status IN ('POSTED', 'REVERSED')
     GROUP BY t.id, t.currency, t.status
)
SELECT transaction_id,
       currency,
       status,
       leg_count,
       total_debits,
       total_credits,
       total_debits - total_credits AS imbalance
  FROM tx_totals
 WHERE total_debits <> total_credits
 ORDER BY ABS(total_debits - total_credits) DESC, transaction_id;


-- ---------------------------------------------------------------------
-- 1b. TRIAL BALANCE: total debits vs credits per currency, plus a grand
--     total row (ROLLUP). Every row must show difference = 0.
-- ---------------------------------------------------------------------
WITH side_totals AS (
    SELECT t.currency,
           SUM(CASE WHEN e.entry_side = 'DEBIT'  THEN e.amount ELSE 0 END) AS total_debits,
           SUM(CASE WHEN e.entry_side = 'CREDIT' THEN e.amount ELSE 0 END) AS total_credits,
           COUNT(DISTINCT t.id) AS transaction_count
      FROM ledger_transactions t
      JOIN ledger_entries e ON e.transaction_id = t.id
     WHERE t.status IN ('POSTED', 'REVERSED')
     GROUP BY t.currency
)
SELECT COALESCE(currency, 'ALL')             AS currency,
       SUM(total_debits)                     AS total_debits,
       SUM(total_credits)                    AS total_credits,
       SUM(total_debits) - SUM(total_credits) AS difference,
       SUM(transaction_count)                AS transaction_count
  FROM side_totals
 GROUP BY ROLLUP (currency)
 ORDER BY GROUPING(currency), currency;


-- ---------------------------------------------------------------------
-- 1c. ACCOUNT BALANCE DRIFT: recorded balance vs balance derived from
--     entries (credits - debits). Includes accounts with no entries.
--     Expected result: ZERO rows.
-- ---------------------------------------------------------------------
WITH derived AS (
    SELECT e.account_id,
           SUM(CASE WHEN e.entry_side = 'CREDIT' THEN e.amount ELSE -e.amount END) AS derived_balance,
           COUNT(*) AS entry_count
      FROM ledger_entries e
     GROUP BY e.account_id
)
SELECT a.id                                   AS account_id,
       a.account_code,
       a.account_type,
       a.currency,
       a.balance                              AS recorded_balance,
       COALESCE(d.derived_balance, 0)         AS derived_balance,
       a.balance - COALESCE(d.derived_balance, 0) AS drift,
       COALESCE(d.entry_count, 0)             AS entry_count
  FROM ledger_accounts a
  LEFT JOIN derived d ON d.account_id = a.id
 WHERE a.balance <> COALESCE(d.derived_balance, 0)
 ORDER BY ABS(a.balance - COALESCE(d.derived_balance, 0)) DESC, a.id;


-- ---------------------------------------------------------------------
-- 2. RUNNING BALANCE & NEGATIVE / INVERSION ANOMALIES
--    Recomputes the chronological running balance per account with a
--    window function and compares it with:
--      * the stored running_balance_after on every entry,
--      * the previous entry's stored balance (chain continuity),
--      * the account's current balance (latest entry only),
--      * the zero floor for WALLET / ASSET accounts.
--    Expected result: ZERO rows.
-- ---------------------------------------------------------------------
WITH ordered_entries AS (
    SELECT e.id            AS entry_id,
           e.account_id,
           e.transaction_id,
           e.created_at,
           e.entry_side,
           e.amount,
           e.running_balance_after,
           CASE WHEN e.entry_side = 'CREDIT' THEN e.amount ELSE -e.amount END AS signed_amount
      FROM ledger_entries e
),
running AS (
    SELECT o.*,
           SUM(o.signed_amount) OVER (
               PARTITION BY o.account_id
               ORDER BY o.created_at, o.entry_id
               ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
           ) AS computed_running_balance,
           LAG(o.running_balance_after) OVER (
               PARTITION BY o.account_id
               ORDER BY o.created_at, o.entry_id
           ) AS previous_recorded_balance,
           ROW_NUMBER() OVER (
               PARTITION BY o.account_id
               ORDER BY o.created_at DESC, o.entry_id DESC
           ) AS recency_rank
      FROM ordered_entries o
),
flagged AS (
    SELECT r.*,
           a.account_code,
           a.account_type,
           a.balance AS current_balance
      FROM running r
      JOIN ledger_accounts a ON a.id = r.account_id
)
SELECT f.account_id,
       f.account_code,
       f.account_type,
       f.entry_id,
       f.transaction_id,
       f.created_at,
       f.entry_side,
       f.amount,
       f.running_balance_after,
       f.computed_running_balance,
       f.current_balance,
       CASE
           WHEN f.computed_running_balance <> f.running_balance_after
               THEN 'RUNNING_BALANCE_MISMATCH'
           WHEN f.previous_recorded_balance IS NOT NULL
                AND f.running_balance_after - f.signed_amount <> f.previous_recorded_balance
               THEN 'BALANCE_CHAIN_BREAK'
           WHEN f.account_type IN ('WALLET', 'ASSET') AND f.computed_running_balance < 0
               THEN 'NEGATIVE_BALANCE'
           WHEN f.recency_rank = 1 AND f.computed_running_balance <> f.current_balance
               THEN 'CURRENT_BALANCE_DRIFT'
       END AS anomaly_type
  FROM flagged f
 WHERE f.computed_running_balance <> f.running_balance_after
    OR (f.previous_recorded_balance IS NOT NULL
        AND f.running_balance_after - f.signed_amount <> f.previous_recorded_balance)
    OR (f.account_type IN ('WALLET', 'ASSET') AND f.computed_running_balance < 0)
    OR (f.recency_rank = 1 AND f.computed_running_balance <> f.current_balance)
 ORDER BY f.account_id, f.created_at, f.entry_id;


-- ---------------------------------------------------------------------
-- 3. PARTITIONED VELOCITY, BURST & OUTLIER ANOMALY DETECTION
--    * Outlier: amount more than 3 standard deviations above the rolling
--      mean of the account's previous 20 entries (needs >= 5 of history).
--      A zero-variance history flags any larger amount.
--    * Burst:   >= 5 entries on one account inside a 60 second window.
--    Tune the constants (20 / 5 / 3 / 60 seconds) to taste.
-- ---------------------------------------------------------------------
WITH entry_base AS (
    SELECT e.id            AS entry_id,
           e.account_id,
           a.account_code,
           a.currency,
           e.transaction_id,
           e.created_at,
           e.entry_side,
           e.amount
      FROM ledger_entries e
      JOIN ledger_accounts a     ON a.id = e.account_id
      JOIN ledger_transactions t ON t.id = e.transaction_id
     WHERE t.status IN ('POSTED', 'REVERSED')
),
scored AS (
    SELECT b.*,
           AVG(b.amount) OVER w         AS rolling_avg,
           STDDEV_POP(b.amount) OVER w  AS rolling_stddev,
           COUNT(*) OVER w              AS history_count,
           LAG(b.created_at) OVER (
               PARTITION BY b.account_id, b.currency
               ORDER BY b.created_at, b.entry_id
           ) AS previous_entry_at,
           COUNT(*) OVER (
               PARTITION BY b.account_id, b.currency
               ORDER BY b.created_at
               RANGE BETWEEN INTERVAL '60 seconds' PRECEDING AND CURRENT ROW
           ) AS entries_in_last_60s
      FROM entry_base b
    WINDOW w AS (
        PARTITION BY b.account_id, b.currency
        ORDER BY b.created_at, b.entry_id
        ROWS BETWEEN 20 PRECEDING AND 1 PRECEDING
    )
)
SELECT s.account_id,
       s.account_code,
       s.currency,
       s.entry_id,
       s.transaction_id,
       s.created_at,
       s.entry_side,
       s.amount,
       ROUND(s.rolling_avg, 4)    AS rolling_avg,
       ROUND(s.rolling_stddev, 4) AS rolling_stddev,
       CASE
           WHEN s.rolling_stddev > 0 THEN ROUND((s.amount - s.rolling_avg) / s.rolling_stddev, 2)
       END                        AS z_score,
       s.entries_in_last_60s,
       s.created_at - s.previous_entry_at AS gap_since_previous_entry,
       (s.history_count >= 5
            AND ((s.rolling_stddev > 0 AND s.amount > s.rolling_avg + 3 * s.rolling_stddev)
              OR (s.rolling_stddev = 0 AND s.amount > s.rolling_avg))) AS is_outlier,
       (s.entries_in_last_60s >= 5) AS is_burst
  FROM scored s
 WHERE (s.history_count >= 5
            AND ((s.rolling_stddev > 0 AND s.amount > s.rolling_avg + 3 * s.rolling_stddev)
              OR (s.rolling_stddev = 0 AND s.amount > s.rolling_avg)))
    OR s.entries_in_last_60s >= 5
 ORDER BY s.account_id, s.created_at, s.entry_id;


-- ---------------------------------------------------------------------
-- 4. SETTLEMENT & DAILY PARTITIONED SUMMARY
--    Daily (UTC) entry counts, debit/credit sums and net flow partitioned
--    by currency and account type, with a cumulative net flow per
--    partition (window function). Swap 'day' for 'hour' for an hourly view.
-- ---------------------------------------------------------------------
WITH daily AS (
    SELECT date_trunc('day', e.created_at AT TIME ZONE 'UTC') AS day,
           a.currency,
           a.account_type,
           COUNT(*)                     AS entry_count,
           COUNT(DISTINCT e.transaction_id) AS transaction_count,
           SUM(CASE WHEN e.entry_side = 'DEBIT'  THEN e.amount ELSE 0 END) AS debit_total,
           SUM(CASE WHEN e.entry_side = 'CREDIT' THEN e.amount ELSE 0 END) AS credit_total
      FROM ledger_entries e
      JOIN ledger_accounts a     ON a.id = e.account_id
      JOIN ledger_transactions t ON t.id = e.transaction_id
     WHERE t.status IN ('POSTED', 'REVERSED')
     GROUP BY 1, a.currency, a.account_type
)
SELECT d.day::date AS day,
       d.currency,
       d.account_type,
       d.entry_count,
       d.transaction_count,
       d.debit_total,
       d.credit_total,
       d.credit_total - d.debit_total AS net_flow,
       SUM(d.credit_total - d.debit_total) OVER (
           PARTITION BY d.currency, d.account_type
           ORDER BY d.day
           ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
       ) AS cumulative_net_flow,
       SUM(d.entry_count) OVER (PARTITION BY d.day, d.currency) AS entries_for_currency_that_day
  FROM daily d
 ORDER BY d.day DESC, d.currency, d.account_type;
