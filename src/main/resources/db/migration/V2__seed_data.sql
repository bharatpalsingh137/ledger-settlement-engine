-- =====================================================================
-- V2: Seed data (development / testing).
-- All seed users share the password:  Password123!
-- =====================================================================

INSERT INTO app_users (username, email, password_hash, role) VALUES
    ('admin',   'admin@ledger.local',   '$2a$10$eaqF4n06I1XwSfYvJnJrV.g1jOw8Hb9x.7eJuOPrGZRxhopfp4Xd6', 'ROLE_ADMIN'),
    ('auditor', 'auditor@ledger.local', '$2a$10$eaqF4n06I1XwSfYvJnJrV.g1jOw8Hb9x.7eJuOPrGZRxhopfp4Xd6', 'ROLE_AUDITOR'),
    ('alice',   'alice@ledger.local',   '$2a$10$eaqF4n06I1XwSfYvJnJrV.g1jOw8Hb9x.7eJuOPrGZRxhopfp4Xd6', 'ROLE_USER'),
    ('bob',     'bob@ledger.local',     '$2a$10$eaqF4n06I1XwSfYvJnJrV.g1jOw8Hb9x.7eJuOPrGZRxhopfp4Xd6', 'ROLE_USER');

-- System accounts (no owner) + sample wallets. Opening balances are backed by seed deposit
-- transactions below so that balance = SUM(credits) - SUM(debits) holds from day one.
INSERT INTO ledger_accounts (account_code, owner_id, account_type, currency, status, balance) VALUES
    ('SYS-SETTLEMENT-USD', NULL, 'SETTLEMENT', 'USD', 'ACTIVE', -1500.0000),
    ('SYS-SETTLEMENT-INR', NULL, 'SETTLEMENT', 'INR', 'ACTIVE', -50000.0000),
    ('SYS-CLEARING-USD',   NULL, 'LIABILITY',  'USD', 'ACTIVE', 0),
    ('SYS-CLEARING-INR',   NULL, 'LIABILITY',  'INR', 'ACTIVE', 0),
    ('SYS-FEE-USD',        NULL, 'REVENUE',    'USD', 'ACTIVE', 0),
    ('SYS-FEE-INR',        NULL, 'REVENUE',    'INR', 'ACTIVE', 0),
    ('WLT-ALICE-USD-0001', (SELECT id FROM app_users WHERE username = 'alice'), 'WALLET', 'USD', 'ACTIVE', 1000.0000),
    ('WLT-BOB-USD-0001',   (SELECT id FROM app_users WHERE username = 'bob'),   'WALLET', 'USD', 'ACTIVE', 500.0000),
    ('WLT-ALICE-INR-0001', (SELECT id FROM app_users WHERE username = 'alice'), 'WALLET', 'INR', 'ACTIVE', 50000.0000);

INSERT INTO ledger_transactions (idempotency_key, transaction_type, status, currency, description) VALUES
    ('seed-deposit-alice-usd', 'DEPOSIT', 'POSTED', 'USD', 'Seed deposit: alice USD wallet'),
    ('seed-deposit-bob-usd',   'DEPOSIT', 'POSTED', 'USD', 'Seed deposit: bob USD wallet'),
    ('seed-deposit-alice-inr', 'DEPOSIT', 'POSTED', 'INR', 'Seed deposit: alice INR wallet');

INSERT INTO ledger_entries (transaction_id, account_id, entry_side, amount, running_balance_after) VALUES
    ((SELECT id FROM ledger_transactions WHERE idempotency_key = 'seed-deposit-alice-usd'),
     (SELECT id FROM ledger_accounts WHERE account_code = 'SYS-SETTLEMENT-USD'), 'DEBIT', 1000.0000, -1000.0000),
    ((SELECT id FROM ledger_transactions WHERE idempotency_key = 'seed-deposit-alice-usd'),
     (SELECT id FROM ledger_accounts WHERE account_code = 'WLT-ALICE-USD-0001'), 'CREDIT', 1000.0000, 1000.0000),
    ((SELECT id FROM ledger_transactions WHERE idempotency_key = 'seed-deposit-bob-usd'),
     (SELECT id FROM ledger_accounts WHERE account_code = 'SYS-SETTLEMENT-USD'), 'DEBIT', 500.0000, -1500.0000),
    ((SELECT id FROM ledger_transactions WHERE idempotency_key = 'seed-deposit-bob-usd'),
     (SELECT id FROM ledger_accounts WHERE account_code = 'WLT-BOB-USD-0001'), 'CREDIT', 500.0000, 500.0000),
    ((SELECT id FROM ledger_transactions WHERE idempotency_key = 'seed-deposit-alice-inr'),
     (SELECT id FROM ledger_accounts WHERE account_code = 'SYS-SETTLEMENT-INR'), 'DEBIT', 50000.0000, -50000.0000),
    ((SELECT id FROM ledger_transactions WHERE idempotency_key = 'seed-deposit-alice-inr'),
     (SELECT id FROM ledger_accounts WHERE account_code = 'WLT-ALICE-INR-0001'), 'CREDIT', 50000.0000, 50000.0000);
