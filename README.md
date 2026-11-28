# Double-Entry Ledger & Settlement Engine

Java 17 · Spring Boot 3.3 · PostgreSQL 16 · Flyway · JWT + RBAC · JUnit 5 + Mockito

A double-entry ledger where every business operation is a balanced set of DEBIT and CREDIT entries,
executed at `SERIALIZABLE` isolation with ordered pessimistic account locks and idempotency keys.

## Accounting model

* **Balance convention:** `balance = SUM(CREDIT) - SUM(DEBIT)` for every account. A DEBIT decreases
  a balance, a CREDIT increases it. `WALLET` and `ASSET` accounts can never go negative (service check
  **and** a database `CHECK`); `SETTLEMENT`, `LIABILITY`, `REVENUE`, `EXPENSE` accounts may.
* **Invariants:** per transaction `SUM(debits) = SUM(credits)`, each amount `> 0.0000`, one currency.
  Enforced in `LedgerTransferService.post(...)`, by `CHECK` constraints and by a deferred constraint trigger
  that re-checks balance at COMMIT.
* **Operations**
  * `P2P_TRANSFER`: debit source, credit destination (+ optional fee leg: set `ledger.fee.rate`).
  * `DEPOSIT`: debit the currency's `SETTLEMENT` account, credit the wallet.
  * `REVERSAL`: mirrors every leg of the original; the original becomes `REVERSED`; a transaction can be reversed once.
* **Concurrency:** `@Transactional(isolation = SERIALIZABLE)`; account rows are locked with
  `SELECT ... FOR UPDATE` one by one in ascending `id` order (no deadlocks on A to B / B to A races).
  `LedgerCommandService` retries serialization/lock failures in a fresh transaction; a retried request
  resolves through its idempotency key.
* **Idempotency:** `Idempotency-Key` header (or `idempotencyKey` body field). A repeat returns the recorded
  transaction (`200`, `idempotentReplay: true`); the same key with a different payload returns `409`.
  Reversals default to the key `reversal-of-<id>`.

## Project layout

```
ledger-engine/
├── pom.xml
├── docker-compose.yml
├── README.md
└── src
    ├── main
    │   ├── java/com/example/ledger
    │   │   ├── LedgerApplication.java
    │   │   ├── domain/        AppUser, LedgerAccount, LedgerTransaction, LedgerEntry + enums
    │   │   ├── repository/    JPA repositories + aggregate projections
    │   │   ├── service/       LedgerTransferService, LedgerCommandService, AccountService, AuthService
    │   │   ├── reconciliation/ReconciliationService, ReconciliationReports, ReconciliationProperties
    │   │   ├── security/      JwtTokenProvider, JwtAuthenticationFilter, SecurityConfig, ...
    │   │   ├── web/           Auth/Account/Transfer/Settlement/Reconciliation controllers
    │   │   ├── dto/           request/response records
    │   │   └── exception/     custom exceptions, ApiError, GlobalExceptionHandler
    │   └── resources
    │       ├── application.yml
    │       ├── db/migration/  V1__init_schema.sql, V2__seed_data.sql
    │       └── sql/reconciliation_queries.sql
    └── test
        ├── java/com/example/ledger
        │   ├── service/LedgerTransferServiceTest.java        (JUnit 5 + Mockito)
        │   ├── security/JwtTokenProviderTest.java
        │   ├── security/SecurityAccessTest.java              (RBAC through the real filter chain)
        │   ├── reconciliation/ReconciliationServiceTest.java (JUnit 5 + Mockito)
        │   └── integration/LedgerIntegrationTest.java        (@SpringBootTest, E2E + concurrency)
        └── resources/application.yml                          (H2 by default, PostgreSQL optional)
```

## Build, test, run

Prerequisites: JDK 17+, Maven 3.9+, Docker (for PostgreSQL).

```bash
# 1. Tests: in-memory H2, no Docker or network needed beyond Maven dependencies
mvn clean test

# 1b. Same tests against PostgreSQL (Flyway migrations + seed data are applied)
docker compose up -d
TEST_DB_URL=jdbc:postgresql://localhost:5432/ledger TEST_DB_USERNAME=ledger TEST_DB_PASSWORD=ledger \
TEST_FLYWAY_ENABLED=true TEST_DDL_AUTO=none mvn test

# 2. Run the application (Flyway creates the schema and seeds data on startup)
docker compose up -d
export JWT_SECRET="$(openssl rand -base64 48)"     # >= 32 bytes; default is for development only
mvn spring-boot:run
```

Swagger UI: http://localhost:8080/swagger-ui.html · Health: http://localhost:8080/actuator/health

### Seed data (Flyway `V2`)

| User      | Role           | Password       | Accounts                                                |
|-----------|----------------|----------------|---------------------------------------------------------|
| `admin`   | `ROLE_ADMIN`   | `Password123!` |                                                         |
| `auditor` | `ROLE_AUDITOR` | `Password123!` |                                                         |
| `alice`   | `ROLE_USER`    | `Password123!` | `WLT-ALICE-USD-0001` (1000 USD), `WLT-ALICE-INR-0001` (50000 INR) |
| `bob`     | `ROLE_USER`    | `Password123!` | `WLT-BOB-USD-0001` (500 USD)                            |

System accounts: `SYS-SETTLEMENT-{USD,INR}` (`SETTLEMENT`), `SYS-CLEARING-{USD,INR}` (`LIABILITY`, reserved
for external rails), `SYS-FEE-{USD,INR}` (`REVENUE`). Opening balances are backed by seed deposit transactions,
so reconciliation is clean from the first run. **Remove V2 (or change the passwords) outside development.**

## curl verification

```bash
BASE=http://localhost:8080
login() { curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
          -d "{\"username\":\"$1\",\"password\":\"Password123!\"}" | sed -E 's/.*"token":"([^"]+)".*/\1/'; }

ALICE=$(login alice); BOB=$(login bob); ADMIN=$(login admin); AUDITOR=$(login auditor)

# Register a brand-new user (ROLE_USER) and receive a JWT
curl -s -X POST $BASE/api/auth/register -H 'Content-Type: application/json' \
  -d '{"username":"carol","email":"carol@example.com","password":"S3cretPassw0rd"}'

# Accounts (ids come from the list)
curl -s $BASE/api/accounts -H "Authorization: Bearer $ALICE"
curl -s $BASE/api/accounts -H "Authorization: Bearer $BOB"
ALICE_USD=$(curl -s $BASE/api/accounts -H "Authorization: Bearer $ALICE" | grep -o '"id":[0-9]*,"accountCode":"WLT-ALICE-USD-0001"' | grep -o '[0-9]*' | head -1)
BOB_USD=$(curl -s $BASE/api/accounts -H "Authorization: Bearer $BOB"   | grep -o '"id":[0-9]*,"accountCode":"WLT-BOB-USD-0001"'   | grep -o '[0-9]*' | head -1)

# Open an additional wallet for yourself
curl -s -X POST $BASE/api/accounts -H "Authorization: Bearer $ALICE" -H 'Content-Type: application/json' \
  -d '{"currency":"USD"}'

# P2P transfer with an idempotency key (201); repeat the exact call (200, idempotentReplay=true)
curl -s -i -X POST $BASE/api/transfers -H "Authorization: Bearer $ALICE" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-transfer-0001' \
  -d "{\"sourceAccountId\":$ALICE_USD,\"destinationAccountId\":$BOB_USD,\"amount\":25.50,\"description\":\"lunch\"}"

# Insufficient funds -> 422, self-transfer -> 400, someone else's account -> 403
curl -s -X POST $BASE/api/transfers -H "Authorization: Bearer $ALICE" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-too-big-0001' \
  -d "{\"sourceAccountId\":$ALICE_USD,\"destinationAccountId\":$BOB_USD,\"amount\":999999}"
curl -s -X POST $BASE/api/transfers -H "Authorization: Bearer $BOB" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-steal-00001' \
  -d "{\"sourceAccountId\":$ALICE_USD,\"destinationAccountId\":$BOB_USD,\"amount\":1}"

# Statement (owner, auditor or admin; another user gets 403)
curl -s "$BASE/api/accounts/$ALICE_USD/entries?page=0&size=10" -H "Authorization: Bearer $ALICE"
curl -s "$BASE/api/accounts/$ALICE_USD" -H "Authorization: Bearer $BOB"            # 403

# Admin-only: deposit and reverse
curl -s -X POST $BASE/api/settlements/deposit -H "Authorization: Bearer $ADMIN" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-deposit-0001' \
  -d "{\"accountId\":$BOB_USD,\"amount\":100.00,\"description\":\"top up\"}"
curl -s -X POST $BASE/api/settlements/deposit -H "Authorization: Bearer $ALICE" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-deposit-0002' \
  -d "{\"accountId\":$BOB_USD,\"amount\":1}"                                         # 403
TX_ID=<id returned by the transfer above>
curl -s -X POST $BASE/api/transfers/$TX_ID/reverse -H "Authorization: Bearer $ADMIN" \
  -H 'Content-Type: application/json' -d '{"reason":"customer request"}'

# Reconciliation (auditor or admin; ROLE_USER gets 403)
for p in summary trial-balance balance-integrity anomalies "daily-summary?days=7"; do
  curl -s "$BASE/api/reconciliation/$p" -H "Authorization: Bearer $AUDITOR"; echo
done
curl -s -i $BASE/api/reconciliation/summary -H "Authorization: Bearer $ALICE" | head -1   # 403
```

### Running the analytical SQL directly

```bash
docker exec -i ledger-postgres psql -U ledger -d ledger < src/main/resources/sql/reconciliation_queries.sql
```

The file holds eight documented queries: 1a unbalanced transactions, 1b trial balance (with `ROLLUP`),
1c balance drift, 2 running-balance/negative/chain-break detection (window functions), 3 rolling z-score outliers and
60-second bursts, 4 daily summary by currency and account type with cumulative net flow.
`ReconciliationService` implements the same checks with portable JPQL (so it also runs on H2); for very large
ledgers run the SQL on a read replica.

## API summary

| Endpoint | Access |
|---|---|
| `POST /api/auth/register`, `POST /api/auth/login` | public |
| `POST /api/accounts` | USER (own wallet), ADMIN (any type/owner) |
| `GET /api/accounts`, `GET /api/accounts/{id}`, `GET /api/accounts/{id}/entries` | owner, AUDITOR, ADMIN (others get 403) |
| `POST /api/transfers` | USER (own source account), ADMIN |
| `POST /api/settlements/deposit`, `POST /api/transfers/{id}/reverse` | ADMIN |
| `GET /api/reconciliation/{summary,trial-balance,balance-integrity,anomalies,daily-summary}` | AUDITOR, ADMIN |

Errors are JSON: `{timestamp,status,error,code,message,path,details[]}`. Codes: `INSUFFICIENT_FUNDS` (422),
`CURRENCY_MISMATCH` (422), `ACCOUNT_NOT_ACTIVE` (409), `DUPLICATE_IDEMPOTENCY_KEY` (409), `INVALID_REQUEST` (400),
`RESOURCE_NOT_FOUND` (404), `ACCESS_DENIED` (403), `UNAUTHORIZED` (401), `VALIDATION_FAILED` (400).

## Configuration

| Property / env var | Default | Purpose |
|---|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | local docker-compose | PostgreSQL connection |
| `JWT_SECRET` | dev placeholder | HMAC key, **must be overridden**, >= 32 bytes |
| `JWT_EXPIRATION_MS` | `3600000` | token lifetime |
| `LEDGER_FEE_RATE` | `0` | e.g. `0.0100` = 1 % fee credited to `SYS-FEE-<CCY>` |
| `LEDGER_RETRY_MAX_ATTEMPTS` | `3` | retries on serialization/lock failures |
| `ledger.reconciliation.*` | see `application.yml` | outlier z-score, burst window/count |

## Notes

* The Hibernate schema is `ddl-auto: none`; Flyway owns the schema. Tests on H2 use `create-drop` instead.
* Entries are created only after account locks are held, so `(created_at, id)` order per account equals the order
  in which balances changed; this is what the running-balance reconciliation relies on.
* JWT roles are re-read from the database on every request (disabled users are rejected immediately).
