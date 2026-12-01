# Digital Wallet Platform

> Deposit. Transfer. Withdraw. Keep money consistent through retries and failures.

A full-stack USD wallet demo based on the project design specification, with simulated banking.

## Product at a glance

- **Move money:** bank deposits, instant wallet transfers, and bank withdrawals.
- **Track money:** available/reserved balances, spending limits, and transaction history.
- **Stay informed:** pending-payment updates and a read/unread notification inbox.
- **Operate the system:** admin reconciliation, accounting checks, and bank fault simulation.

**Demo journey:** Alice deposits **$100** → sends Bob **$12.50** → withdraws **$20** → Alice has **$67.50**, Bob **$12.50**.

## 1. High-level design

```mermaid
flowchart TB
    U["Customer and admin browsers"] --> G["React UI served by Nginx"]
    G --> A["auth-service"]
    G --> W["wallet-service"]
    G --> N["notification-service"]
    G -->|"Bank fault controls"| B["bank-simulator"]
    W -. "JWT verification via JWKS" .-> A
    N -. "JWT verification via JWKS" .-> A
    A --> AD[("auth DB")]
    W --> WD[("wallet DB")]
    N --> ND[("notification DB")]
    W -->|"HTTP: query, CHARGE, PAYOUT"| B["bank-simulator"]
    B -->|"Signed webhook"| W
    W -->|"Publish committed outbox events"| K["Kafka: wallet.events"]
    K -->|"Deliver wallet events"| N
```

| Component | Responsibility | Data ownership |
| --- | --- | --- |
| `web` | Serves the React UI, routes API traffic, and exposes the admin console | No database |
| `auth-service` | Registers users, issues JWTs, and publishes verification keys | Users and password hashes |
| `wallet-service` | Moves money, enforces limits, settles bank operations, and publishes events | Accounts, ledger, payment state, idempotency, and outbox |
| `bank-simulator` | Simulates charges and payouts, sends signed callbacks, and supports fault presets | Bank transactions held in memory |
| `notification-service` | Consumes wallet events and serves customer inboxes | Notifications and processed event IDs |

The Maven build also includes `common`, a shared Java library. Wallet and notification services verify JWTs locally using auth-service's public keys. Each persisted service owns a separate database and uses Flyway migrations.

## 2. Database design

| Database | Tables and responsibilities |
| --- | --- |
| Auth | `app_user` stores customer identities and credentials. |
| Wallet | `account` stores user wallets, the external bank account, and the payout hold account. `ledger_entry` references an account and records immutable, balanced postings in integer cents. |
| Wallet | `transfer` references both wallets. `operation` tracks a wallet's deposit or withdrawal. `daily_usage` tracks spending by wallet and UTC date. |
| Wallet | `idempotency` stores the request hash and original response per user, endpoint, and key. `outbox` holds committed events until publication. |
| Notification | `processed_event` deduplicates Kafka events by ID. `notification` stores each recipient's inbox entries. |

### Core schema relationships

```mermaid
erDiagram
    ACCOUNT ||--o{ LEDGER_ENTRY : records
    ACCOUNT ||--o{ TRANSFER : sends
    ACCOUNT ||--o{ TRANSFER : receives
    ACCOUNT ||--o{ OPERATION : owns
    ACCOUNT ||--o{ DAILY_USAGE : tracks
```

- **Accounts and ledger.** The unique `account.user_id` allows one wallet per customer. Each ledger entry references an account and has a unique `(account_id, sequence)` for statement pagination. A shared `posting_id` groups the entries for a single posting. PostgreSQL checks that they sum to zero at commit.
- **Payments and limits.** `transfer.from_wallet_id` and `transfer.to_wallet_id` reference the two accounts. `operation.wallet_id` references the wallet for a deposit or withdrawal. `daily_usage` uses `(wallet_id, day)` as its primary key, with the day measured in UTC.
- **Idempotency and delivery.** `idempotency` uses `(user_id, endpoint, key)` as its primary key. `outbox.event_id` is unique, and `sent_at IS NULL` identifies events awaiting publication. The notification database uses `event_id` as the processed-event primary key and enforces one notification per `(event_id, user_id)`.

Foreign keys shown above stay within the wallet database. User and event IDs connect records across service boundaries through API calls and events.

## 3. Money movement and reliability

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

### Ledger postings

| Operation | Balance decreases | Balance increases |
| --- | --- | --- |
| Transfer | Sender wallet | Recipient wallet |
| Deposit confirmed | `EXTERNAL_BANK` | Customer wallet |
| Withdrawal requested | Customer wallet | `PAYOUT_HOLD` |
| Withdrawal confirmed | `PAYOUT_HOLD` | `EXTERNAL_BANK` |
| Withdrawal declined | `PAYOUT_HOLD` | Customer wallet |

Each posting adds up to zero. PostgreSQL rejects unbalanced postings at commit and blocks changes to existing ledger entries.

## 4. Live demo walkthrough

The project specification defines seven baseline checks. Run B2–B6 in the browser with fresh Alice and Bob accounts and the bank simulator set to **Normal**. Run B7 with an HTTP client such as curl or Bruno.

| Step | What to do | What to show |
| --- | --- | --- |
| B1. Startup | Start the stack using the commands under [Try it](#try-it), then run `docker compose ps`. | Every container reports `healthy` with no additional initialization after startup. |
| B2. Register and open wallets | Register Alice and Bob, sign in as each customer, and open their wallets. | Each customer has one wallet with a **$0.00** balance. |
| B3. Deposit | As Alice, select **Add money** and enter **$100.00**. Open Activity and Notifications. Save the deposit ID from the response for B7. | The deposit moves from `PENDING` to `SUCCEEDED`. Alice has **$100.00**, one deposit entry, and one new notification. |
| B4. Transfer | As Alice, look up Bob by username and send **$12.50** with the note `Lunch`. Open both customers' activity and inboxes. | Alice has **$87.50** and Bob has **$12.50**. Both see the transfer note, running balance, and a new notification. |
| B5. Withdraw | As Alice, withdraw **$20.00**. Watch the operation status and reserved balance. | While pending, **$20.00** is reserved. After success, reserved funds return to **$0.00** and Alice's available balance is **$67.50**. She sees notifications for the withdrawal request and settlement. |
| B6. Invalid operations | As Alice, try sending **$80.00** to Bob, sending **$1.00** to yourself, and looking up an unused username. | The UI shows the errors for `INSUFFICIENT_FUNDS`, `SAME_WALLET`, and `WALLET_NOT_FOUND`, respectively. Neither balance changes and no transfer entry is added. |
| B7. Access control | Send `GET /api/v1/wallets/me` without an Authorization header. Then send `GET /api/v1/deposits/{id}` using Alice's deposit ID and Bob's bearer token. | The unauthenticated wallet request returns `401 UNAUTHENTICATED`. Bob's attempt to read Alice's deposit returns `404 NOT_FOUND`. |

For B3–B6, use Chrome DevTools **Network → Fetch/XHR** with the filter `method:POST` to show submitted money requests. Change the filter to `lookup` to show username searches. Select a request and open **Response** to show its business result or error code.

### B7. Verify access control with curl

1. In Terminal, request the current wallet without an Authorization header.

   ```sh
   curl -i 'http://127.0.0.1:8080/api/v1/wallets/me'
   ```

   Verify HTTP `401` and the response code `UNAUTHENTICATED`.

2. In Alice's Chrome window, open **Network → deposits (202) → Response** and copy the `id` from her B3 deposit. In Bob's window, sign in and copy the value of `wallet.token` from **DevTools → Application → Session storage → http://127.0.0.1:8080**. Use the same local origin when signing in and sending requests.

   In the default macOS Terminal shell (zsh), run each line and paste the requested value at the prompt.

   ```zsh
   read -r 'DEPOSIT_ID?Paste Alice’s deposit ID: '
   read -rs 'BOB_TOKEN?Paste Bob’s token (hidden): '
   printf '\n'
   curl -i \
     -H "Authorization: Bearer $BOB_TOKEN" \
     "http://127.0.0.1:8080/api/v1/deposits/$DEPOSIT_ID"
   unset BOB_TOKEN DEPOSIT_ID
   ```

   Verify HTTP `404` and the response code `NOT_FOUND`. To confirm the deposit ID exists, open the same deposit in Alice's Activity first. Keep Bob's token out of the recording.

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
