# Digital Wallet architecture

## Scope and technology

Four independently deployed Java 21 / Spring Boot 3.5 services, a React 19 / TypeScript / Ant Design SPA served through Nginx, PostgreSQL 16, Kafka, Flyway, Spring Data JPA, explicit SQL for money operations, Resilience4j, springdoc OpenAPI and Swagger UI, Micrometer / OpenTelemetry, Prometheus, Grafana, Jaeger. Maven reactor aggregates builds without sharing service domain entities or database tables. No distributed transaction, service registry or configuration server.

## Data ownership and communication

- auth-service owns `app_user` in database `auth` and generates an RSA keypair at startup. JWTs expire in 30 minutes. Wallet and notification services validate issuer, expiry, signature and roles using JWKS without per-request authentication RPCs.
- wallet-service owns accounts, immutable ledger entries, transfers, deposit/withdrawal operations, daily usage, idempotency records and outbox in database `wallet`.
- notification-service owns processed-event IDs and notifications in database `notification`.
- bank-simulator owns in-memory transactions keyed by reference; this intentionally simulates an external bank rather than sharing wallet state.
- Nginx serves the SPA and routes API/documentation requests. Only its host port is published.

Database roles can connect only to their own database. Tables are created exclusively by Flyway. Hibernate validates mappings.

## Money model and transactions

All amounts are signed 64-bit integer cents; USD only. User balances and payout hold are nonnegative. EXTERNAL_BANK can be negative. Every posting is balanced; an immutable-ledger trigger rejects UPDATE/DELETE, and a deferred constraint trigger rejects unbalanced postings at commit.

Account rows hold cached balances and per-account entry sequences. Under a database transaction, involved accounts are locked in lexicographically sorted ID order. Balance and daily usage checks, ledger entries, account balances, business record, idempotency response and outbox are committed together. Daily usage is scoped by wallet and UTC date. Failed withdrawals release the allowance from their original request date, including after UTC midnight. Database deadlock/serialization failures retry the whole transaction up to three times after the first attempt.

The database, rather than JVM synchronization, arbitrates competing operations. The two system accounts serialize some settlements; this is a deliberate simplicity tradeoff for the demo, not a throughput-optimized banking ledger.

## Idempotency

The durable primary key is `(user_id, endpoint, key)`. A transaction-scoped PostgreSQL advisory lock prevents overlapping execution of the same logical key across service instances. A competing request receives 409 and Retry-After: 1. A successful operation stores its status, response body and Location in the same transaction. Replays return those exact status/body values plus Idempotent-Replayed: true; different canonical request data returns 422. Rejected transactions leave no idempotency row. Records are retained indefinitely in this demo, exceeding the 24-hour minimum.

## State transitions

- Transfer: atomically create COMPLETED and debit/credit both wallets. No cancellation.
- Deposit: create PENDING without posting; submit CHARGE using the deposit ID as bank reference; SUCCEEDED posts bank -> wallet, FAILED posts nothing.
- Withdrawal: create PENDING and post wallet -> PAYOUT_HOLD; SUCCEEDED posts hold -> bank; FAILED posts hold -> wallet and releases daily usage. No cancellation.

Terminal status is immutable in both application logic and a database trigger. The bank result must match reference, type and amount.

## Asynchronous bank integration

A database-backed pending-operation scanner claims work briefly, commits, then performs HTTP outside the transaction. It runs on virtual threads with bounded concurrency. Reconciliation queries the bank, resubmits unknown references with the same ID, and keeps outcomes unknown after network/timeout/5xx failures. No operation is failed merely because it is old. Resilience4j supplies bounded retries with exponential randomized backoff and a circuit breaker. Pending work survives process restarts.

Webhooks authenticate the raw bytes with HMAC-SHA256 over `timestamp + '.' + body`, enforce timestamp freshness, and share the settlement method with reconciliation. Settlement re-locks accounts and the operation, rechecks PENDING, and commits money/state/event together. Duplicate and racing results return harmlessly.

## Kafka delivery

Outbox entries are inserted only with committed business state. A separate relay claims a global advisory lock, sends in sequence, waits for broker acknowledgement and marks sent. Crash after send/before commit causes a duplicate, never a missing event. Kafka partitions by aggregate ID; the topic has three partitions. API transactions never wait for Kafka. A relay transaction can wait for Kafka, but it locks no wallet rows.

The consumer commits processed-event ID and all recipient notifications together in PostgreSQL before acknowledging Kafka. Redelivery is deduplicated. Malformed messages are acknowledged only after their original key/value is acknowledged on wallet.events.dlt. Unknown types/versions are ignored.

## Reads, security and operations

Ledger pagination uses monotonically increasing account sequence; other lists use immutable sequence cursors. Ownership checks return 404 for other users' resources. Integrity checks run at REPEATABLE READ across all six invariants. Secrets are environment variables; local `.env` is ignored. Error bodies follow application/problem+json and omit SQL/stack details. Notes/display names render as React text. Tokens live in sessionStorage and 401 signs the user out.

Structured JSON logs, Prometheus metrics and W3C HTTP trace propagation are configured from the beginning. A bank settlement observation creates the parent span for its webhook request. Provisioned Grafana shows traffic, errors, p95, outcomes, pending work, outbox and breaker state. Images run as non-root users; services shut down gracefully.

## Implementation sequence

1. Contracts, schema, transaction/state-machine design.
2. Build/deployment foundations and authentication.
3. Wallet, ledger, transfer, concurrency and idempotency.
4. Bank simulator and durable deposit/withdrawal recovery.
5. Outbox and notifications.
6. User/admin frontend and operational dashboards.
7. Real PostgreSQL/Kafka integration tests, HTTP/failure acceptance tests and browser verification.

## Core wallet ER diagram

```mermaid
erDiagram
    ACCOUNT ||--o{ LEDGER_ENTRY : records
    ACCOUNT ||--o{ TRANSFER : sends
    ACCOUNT ||--o{ TRANSFER : receives
    ACCOUNT ||--o{ OPERATION : owns
    ACCOUNT ||--o{ DAILY_USAGE : limits
    ACCOUNT {
        string id PK
        string user_id UK
        string kind
        bigint balance
        bigint entry_sequence
    }
    LEDGER_ENTRY {
        string id PK
        string posting_id
        string account_id FK
        bigint sequence
        bigint amount
        bigint balance_after
        string reference_id
    }
    TRANSFER {
        string id PK
        string from_wallet_id FK
        string to_wallet_id FK
        bigint amount
        string status
    }
    OPERATION {
        string id PK
        string wallet_id FK
        string type
        string status
        bigint amount
        date limit_day
        timestamp next_attempt_at
    }
    DAILY_USAGE {
        string wallet_id PK,FK
        date day PK
        bigint amount
    }
    IDEMPOTENCY {
        string user_id PK
        string endpoint PK
        string key PK
        string request_hash
        string response_body
    }
    OUTBOX {
        bigint seq PK
        string event_id UK
        string aggregate_id
        string body
        timestamp sent_at
    }
```

Idempotency and outbox records are transactionally related to operations, not cross-service foreign keys. Their aggregate/user identifiers also apply to transfers and therefore are intentionally not modeled as a foreign key to a single operation table.

## Deposit and withdrawal states

```mermaid
stateDiagram-v2
    [*] --> PENDING: local transaction commits
    PENDING --> PENDING: timeout / bank down / missing result
    PENDING --> SUCCEEDED: confirmed bank success
    PENDING --> FAILED: confirmed bank failure
    SUCCEEDED --> [*]
    FAILED --> [*]
```

## Withdrawal sequence

```mermaid
sequenceDiagram
    participant UI as Browser
    participant W as Wallet API
    participant D as Wallet PostgreSQL
    participant J as Pending scanner
    participant B as Bank
    participant R as Outbox relay
    participant K as Kafka
    participant N as Notifications
    UI->>W: POST withdrawal + Idempotency-Key
    W->>D: BEGIN; claim key; lock accounts; check limits
    W->>D: wallet -> hold; PENDING; response; outbox
    W->>D: COMMIT
    W-->>UI: 202 PENDING + Location
    J->>D: Claim pending work; commit
    J->>B: Query / submit PAYOUT with same reference
    B-->>W: Signed webhook (may repeat or be absent)
    W->>D: Lock accounts + operation; check PENDING
    W->>D: Post result; terminal status; outbox; COMMIT
    Note over J,B: Reconciliation repeats query/submit after uncertain outcomes
    R->>D: Read committed unsent events
    R->>K: Send by aggregate ID, in order
    K-->>R: Acknowledgement
    R->>D: Mark sent
    K->>N: At-least-once delivery
    N->>N: Transaction: deduplicate + create notifications
    N-->>K: Commit offset
    UI->>W: Poll current withdrawal status
    W-->>UI: SUCCEEDED or FAILED
```
