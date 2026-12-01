# Digital Wallet Platform

> Deposit. Transfer. Withdraw. Keep money consistent through retries and failures.

A full-stack USD wallet demo based on the project design specification, with simulated banking.

## Product at a glance

- **Move money:** bank deposits, instant wallet transfers, and bank withdrawals.
- **Track money:** available/reserved balances, spending limits, and transaction history.
- **Stay informed:** pending-payment updates and a read/unread notification inbox.
- **Operate the system:** admin reconciliation, accounting checks, and bank fault simulation.

**Demo journey:** Alice deposits **$100** → sends Bob **$12.50** → withdraws **$20** → Alice has **$67.50**, Bob **$12.50**.

## High-level design

```mermaid
flowchart LR
    U["React SPA"] --> G["Nginx"]
    G --> A["auth-service"]
    G --> W["wallet-service"]
    G --> N["notification-service"]
    W -. "JWT verification via JWKS" .-> A
    N -. "JWT verification via JWKS" .-> A
    A --> AD[("auth DB")]
    W --> WD[("wallet DB")]
    N --> ND[("notification DB")]
    W -->|"HTTP: query, CHARGE, PAYOUT"| B["bank-simulator"]
    B -->|"Signed webhook"| W
    W -->|"Outbox relay"| K["Kafka: wallet.events"]
    K --> N
```

The Maven project contains four independently deployed Spring Boot services. The `web` module contains the UI and Nginx proxy. The `common` module contains shared Java utilities. The bank simulator keeps its own in-memory transaction state.

## Database design

| Database | Tables and responsibilities |
| --- | --- |
| Auth | `app_user` stores customer identities and credentials. |
| Wallet | `account` stores user wallets, the external bank account, and the payout hold account. `ledger_entry` references an account and records immutable, balanced postings in integer cents. |
| Wallet | `transfer` references both wallets. `operation` tracks a wallet's deposit or withdrawal. `daily_usage` tracks spending by wallet and UTC date. |
| Wallet | `idempotency` stores the request hash and original response per user, endpoint, and key. `outbox` holds committed events until publication. |
| Notification | `processed_event` deduplicates Kafka events by ID. `notification` stores each recipient's inbox entries. |

## How money moves

### Transfer — synchronous settlement

```mermaid
sequenceDiagram
    participant UI as Alice (browser)
    participant W as wallet-service
    participant DB as Wallet PostgreSQL
    participant K as Kafka
    participant N as notification-service
    UI->>W: POST transfer with Idempotency-Key
    W->>DB: Begin and claim key
    W->>DB: Lock both accounts in ID order
    W->>DB: Check balance and daily limit
    W->>DB: Update balances and usage, write transfer and two ledger entries
    W->>DB: Store response and outbox event, then commit
    W-->>UI: 201 COMPLETED
    W->>K: Relay publishes transfer.completed
    K->>N: Deliver event for both recipients
```

### Deposit — credit after bank confirmation

```mermaid
sequenceDiagram
    participant UI as Alice (browser)
    participant W as wallet-service
    participant DB as Wallet PostgreSQL
    participant B as bank-simulator
    UI->>W: POST deposit with Idempotency-Key
    W->>DB: Commit PENDING operation and original response
    W-->>UI: 202 PENDING
    W->>B: Query reference or submit CHARGE using deposit ID
    B-->>W: Signed callback or result from reconciliation query
    alt Confirmed success
        W->>DB: Post EXTERNAL_BANK to wallet and commit SUCCEEDED with outbox event
    else Confirmed failure
        W->>DB: Commit FAILED with outbox event and zero balance change
    else Outcome unknown
        W->>DB: Keep PENDING for reconciliation
    end
    UI->>W: Poll deposit status
```

### Withdrawal — reserve first, then settle or release

```mermaid
sequenceDiagram
    participant UI as Alice (browser)
    participant W as wallet-service
    participant DB as Wallet PostgreSQL
    participant B as bank-simulator
    UI->>W: POST withdrawal with Idempotency-Key
    W->>DB: Lock accounts and check balance and daily limit
    W->>DB: Post wallet to PAYOUT_HOLD and commit PENDING, response, and outbox
    W-->>UI: 202 PENDING
    W->>B: Query reference or submit PAYOUT using withdrawal ID
    B-->>W: Signed callback or result from reconciliation query
    alt Confirmed success
        W->>DB: Post PAYOUT_HOLD to EXTERNAL_BANK and commit SUCCEEDED with outbox event
    else Confirmed failure
        W->>DB: Return reserve to wallet, release original daily usage, and commit FAILED with outbox event
    else Outcome unknown
        W->>DB: Keep PENDING and retain the reserve
    end
    UI->>W: Poll withdrawal status
```

**Request and bank idempotency.** A retry with the same key and payload replays the stored HTTP response. A changed payload receives `422`, and a request still executing under the same key can return `409`. Bank retries reuse the operation ID as the reference. The signed webhook and reconciliation job use the same settlement path, which locks the operation and applies the result only while it is `PENDING`. Pending operations remain available for reconciliation after a wallet-service restart.

**Outbox and Kafka.** Wallet transactions commit business changes and their outbox events together. The relay publishes committed rows and marks them sent after Kafka acknowledges publication. An outage leaves rows available for retry. A crash after publication can cause redelivery, so the notification consumer saves the event ID and recipient notifications in one database transaction before acknowledging Kafka. A replay of that event produces zero additional notifications.

## Edge cases covered

- **Concurrent spending** → ordered database locks prevent overspending and daily-limit bypass; retryable conflicts retry the transaction.
- **Double-clicks / lost responses** → reuse the same idempotency key to replay the original result without another debit; changed payloads are rejected.
- **Bank timeout / missing callback** → keep the payment pending and query the bank using the same reference; refund only on confirmed failure.
- **Duplicate callbacks / competing recovery jobs** → one locked settlement path applies the result once; invalid signatures and stale callbacks are rejected.
- **Withdrawal fails after UTC midnight** → restore reserved funds and release the original day's allowance.
- **Wallet crashes mid-workflow** → persisted pending work resumes after restart; committed idempotency records protect retries.
- **Kafka outage / event redelivery** → outbox retries publication; consumer deduplication prevents duplicate notifications. Malformed messages go to a dead-letter topic.
- **Invalid input / unauthorized access** → amount validation, JWT checks, and resource ownership protect payment APIs; cursor pagination keeps existing history stable during new writes.

**Outcome:** retries preserve payment identity, uncertain bank results stay pending, and notification delivery can recover independently.

## Stack

- **Frontend:** React · TypeScript · Ant Design · Nginx.
- **Backend:** Java 21 · Spring Boot · JPA + JdbcTemplate · Flyway · OpenAPI / Swagger UI.
- **Infrastructure:** PostgreSQL · Kafka · Resilience4j · Docker Compose · Micrometer / OpenTelemetry.
- **Services:** authentication, wallet, bank simulator, and notifications; separate databases/users for persisted service data.

## Validation

- **14 JUnit tests** and **17 Full HTTP acceptance scenarios** passed in the recorded run.
- **2,000 transfers / 32 threads**, competing spenders, bank failures, Kafka recovery, and wallet crash recovery exercised.
- Customer/admin browser flows and security checks verified; evidence and limits documented below.

## Try it

Requires Docker with Compose and Python 3.

```sh
git clone https://github.com/Irenezhangtt/DigitalWallet.git
cd DigitalWallet
python3 scripts/setup.py
docker compose up --build -d --wait
```

- **App:** http://localhost:8080 — register two customers and open their wallets.
- **Admin:** credentials are generated in the Git-ignored `.env` (`ADMIN_USERNAME` / `ADMIN_PASSWORD`).
- **Stop:** `docker compose down` preserves database volumes.

**Demo scope:** simulated bank with in-memory state; auth restarts require login again; UI retry keys are not restored after reload. System-account locking favors correctness over settlement throughput.

[Architecture & diagrams](docs/architecture.md) · [Verification & evidence](docs/verification.md) · [Requirements & test commands](docs/requirements.md)
