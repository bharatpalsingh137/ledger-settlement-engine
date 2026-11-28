-- =====================================================================
-- V1: Core schema for the double-entry ledger.
-- Balance convention: balance = SUM(CREDIT) - SUM(DEBIT) for every account.
-- =====================================================================

CREATE TABLE app_users (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(50)  NOT NULL,
    email         VARCHAR(150) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(32)  NOT NULL,
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_app_users_username UNIQUE (username),
    CONSTRAINT uq_app_users_email    UNIQUE (email),
    CONSTRAINT ck_app_users_role CHECK (role IN ('ROLE_USER', 'ROLE_AUDITOR', 'ROLE_ADMIN'))
);

CREATE TABLE ledger_accounts (
    id           BIGSERIAL PRIMARY KEY,
    account_code VARCHAR(80)    NOT NULL,
    owner_id     BIGINT         REFERENCES app_users (id),
    account_type VARCHAR(32)    NOT NULL,
    currency     VARCHAR(3)     NOT NULL,
    status       VARCHAR(16)    NOT NULL DEFAULT 'ACTIVE',
    balance      NUMERIC(19, 4) NOT NULL DEFAULT 0,
    version      BIGINT         NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_ledger_accounts_code UNIQUE (account_code),
    CONSTRAINT ck_ledger_accounts_type CHECK (account_type IN
        ('ASSET', 'LIABILITY', 'WALLET', 'REVENUE', 'EXPENSE', 'SETTLEMENT')),
    CONSTRAINT ck_ledger_accounts_status CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    CONSTRAINT ck_ledger_accounts_currency CHECK (currency ~ '^[A-Z]{3}$'),
    -- Wallet and asset accounts may never go negative.
    CONSTRAINT ck_ledger_accounts_protected_balance CHECK (
        account_type NOT IN ('WALLET', 'ASSET') OR balance >= 0)
);

CREATE INDEX idx_ledger_accounts_owner ON ledger_accounts (owner_id);
CREATE INDEX idx_ledger_accounts_type_currency ON ledger_accounts (account_type, currency);

CREATE TABLE ledger_transactions (
    id                     BIGSERIAL PRIMARY KEY,
    idempotency_key        VARCHAR(100) NOT NULL,
    transaction_type       VARCHAR(32)  NOT NULL,
    status                 VARCHAR(16)  NOT NULL,
    currency               VARCHAR(3)   NOT NULL,
    description            VARCHAR(500),
    reverses_transaction_id BIGINT      REFERENCES ledger_transactions (id),
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_ledger_transactions_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ck_ledger_transactions_type CHECK (transaction_type IN
        ('P2P_TRANSFER', 'DEPOSIT', 'SETTLEMENT', 'REVERSAL')),
    CONSTRAINT ck_ledger_transactions_status CHECK (status IN ('POSTED', 'REVERSED', 'FAILED')),
    CONSTRAINT ck_ledger_transactions_currency CHECK (currency ~ '^[A-Z]{3}$')
);

-- A transaction can be reversed at most once.
CREATE UNIQUE INDEX uq_ledger_transactions_reverses
    ON ledger_transactions (reverses_transaction_id)
    WHERE reverses_transaction_id IS NOT NULL;
CREATE INDEX idx_ledger_transactions_created_at ON ledger_transactions (created_at);

CREATE TABLE ledger_entries (
    id                    BIGSERIAL PRIMARY KEY,
    transaction_id        BIGINT         NOT NULL REFERENCES ledger_transactions (id),
    account_id            BIGINT         NOT NULL REFERENCES ledger_accounts (id),
    entry_side            VARCHAR(8)     NOT NULL,
    amount                NUMERIC(19, 4) NOT NULL,
    running_balance_after NUMERIC(19, 4) NOT NULL,
    created_at            TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT ck_ledger_entries_side CHECK (entry_side IN ('DEBIT', 'CREDIT')),
    CONSTRAINT ck_ledger_entries_amount CHECK (amount > 0)
);

CREATE INDEX idx_ledger_entries_account_time ON ledger_entries (account_id, created_at, id);
CREATE INDEX idx_ledger_entries_transaction ON ledger_entries (transaction_id);

-- Database-level safety net: at COMMIT, every transaction's debits must equal its credits.
CREATE OR REPLACE FUNCTION ledger_assert_balanced() RETURNS trigger AS $$
DECLARE
    total_debits  NUMERIC;
    total_credits NUMERIC;
BEGIN
    SELECT COALESCE(SUM(amount) FILTER (WHERE entry_side = 'DEBIT'), 0),
           COALESCE(SUM(amount) FILTER (WHERE entry_side = 'CREDIT'), 0)
      INTO total_debits, total_credits
      FROM ledger_entries
     WHERE transaction_id = NEW.transaction_id;

    IF total_debits <> total_credits THEN
        RAISE EXCEPTION 'Unbalanced ledger transaction %: debits=% credits=%',
            NEW.transaction_id, total_debits, total_credits
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_assert_balanced();
