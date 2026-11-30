# Specification-to-implementation mapping

A Java microservice implementation of **Digital Wallet Platform: Requirements Specification** (`java-microservice-project-specification.pdf`, dated 2026-11-22), targeting the **Full** delivery level.

Customers can register, open a USD wallet, deposit money, transfer to another customer, withdraw to a simulated bank, and read transaction notifications. The implementation combines an immutable double-entry ledger, database transactions and locks, durable idempotency, an outbox, signed bank callbacks, and reconciliation.

This reference follows the specification's sections **1–11**. Every numbered requirement, including the six ledger invariants, has a requirement-to-code mapping. The original PDF is the requirements baseline; implementation choices and evidence limits are identified explicitly below.

## Contents

- [Quick start](#quick-start)
- [How to read the requirement mappings](#how-to-read-the-requirement-mappings)
- [1. Delivery levels](#1-delivery-levels)
- [2. System overview](#2-system-overview)
- [3. Services and data ownership](#3-services-and-data-ownership)
- [4. Business rules](#4-business-rules)
- [5. Functional requirements](#5-functional-requirements)
- [6. API](#6-api)
- [7. Events](#7-events)
- [8. Non-functional requirements](#8-non-functional-requirements)
- [9. Frontend](#9-frontend)
- [10. Technology and constraints](#10-technology-and-constraints)
- [11. Acceptance tests](#11-acceptance-tests)
- [Configuration and implementation choices](#configuration-and-implementation-choices)

## Quick start

Prerequisites: Docker Desktop, or Docker Engine with Docker Compose; Python 3 for generating the local environment file.

```sh
git clone https://github.com/Irenezhangtt/DigitalWallet.git
cd DigitalWallet
python3 scripts/setup.py
docker compose up --build -d --wait
```

Open **http://localhost:8080**. Register two customers and open their wallets. The bank is simulated; no real bank account or real money is involved.

[`scripts/setup.py`][setup] creates an ignored `.env` from [`.env.example`][env] with generated local credentials. Alternatively, copy the example and replace its placeholders. Read `ADMIN_USERNAME` and `ADMIN_PASSWORD` from `.env` to access the administration console. Grafana uses `ADMIN_USERNAME` and `GRAFANA_PASSWORD`.

The default edge port is configurable through `HTTP_PORT`. Only the edge is published, bound to loopback. Initial builds need network access and several GB of free disk space. Existing database volumes retain their original passwords; editing `.env` does not rotate database credentials already stored in those volumes.

```sh
docker compose ps
docker compose logs -f wallet-service
docker compose down
```

`down` retains the data volumes. The database migrations, service configuration and dashboards are versioned; runtime credentials and build output are excluded from Git.

## How to read the requirement mappings

Each row contains the **original requirement ID**, its expected behavior, the implementing **file and method or database object**, and the relevant evidence.

| Evidence label | Location and meaning |
| --- | --- |
| HTTP B2–B7 / F1–F17 | [Acceptance runner][http]. B numbers follow the specification's baseline scenarios; F1–F17 correspond to its Full scenarios 1–17. |
| JUnit | [WalletIntegrationTest][junit]: real PostgreSQL and Kafka through Testcontainers. Specific test names are indexed in section 11. |
| Security | [Security/contract smoke suite][security]: JWT/JWKS, password byte limit, amount types and bounds, pagination validation, role isolation, rate limiting and OpenAPI server URLs. |
| Bank | [Standalone bank smoke suite][bank-smoke]: a real bank-service process and a local webhook receiver, without Docker. |
| Recovery / Signature | [Worker-capacity recovery test][recovery-test] / [HMAC test][signature-test]. |
| Manual | Browser or operational checks recorded in the [verification report][verification]. |
| Review | The linked implementation provides the mechanism; there is no dedicated automated assertion for that entire requirement. |

**Implementation coverage and test coverage are distinct.** A successful scenario is evidence for the behavior it exercises, not proof of every possible failure timing. Manual and review-only evidence is labeled accordingly. Recorded verification includes **14 JUnit tests**, the **17 Full HTTP scenarios**, additional wallet restart recovery, security checks and browser flows; retained outputs are linked in section 11.

## 1. Delivery levels

| Specification level | Required scope | This implementation |
| --- | --- | --- |
| Baseline | All five application components communicate and complete customer flows under nominal conditions: dependencies available, successful bank results, one callback, no overlapping requests or service interruption. | The same deployment serves the customer SPA, authentication, wallet operations, bank callbacks, Kafka events and notifications. B1–B7 are mapped in section 11. |
| Full | Baseline plus correctness under concurrency, dependency failures and restarts, and the specified security and operational requirements. | PostgreSQL locking and constraints, durable request responses, asynchronous bank work, reconciliation, ordered outbox publishing, consumer deduplication, administration and observability. Each requirement is mapped below. |

There is no separate reduced baseline implementation. Baseline scenarios run against the Full-oriented service topology.

## 2. System overview

```mermaid
flowchart LR
    Browser[Browser] -->|HTTP / JSON / JWT| Web[web: React + Nginx]
    Web --> Auth[auth-service]
    Web --> Wallet[wallet-service]
    Web --> Notifications[notification-service]
    Web -->|fault controls| Bank[bank-simulator]
    Auth --> AuthDB[(auth database)]
    Wallet --> WalletDB[(wallet database)]
    Notifications --> NotificationDB[(notification database)]
    Wallet -->|REST + API key| Bank
    Bank -->|HMAC-signed webhook| Wallet
    Wallet -->|transactional outbox relay| Kafka[Kafka: wallet.events]
    Kafka --> Notifications
```

The browser uses the edge origin. [Nginx][edge] serves the SPA and routes requests by path. Wallet-to-bank requests and bank-to-wallet callbacks use the internal network. Wallet and notification services validate JWTs using authentication-service public keys.

Each service owns its data. A single PostgreSQL server hosts **three databases with separate users**, initialized by [`infra/postgres/init.sh`][db-init]. Runtime services do not access another service's tables. Further schema and transaction diagrams are in [the architecture document][architecture].

## 3. Services and data ownership

| Component | Specification responsibility | Implementation and owned state |
| --- | --- | --- |
| `auth-service` | Registration, login, JWT issuance, public keys. | [AuthController][auth-api], [AuthSecurity][auth-security], [AppUser][auth-user]; `auth.app_user` stores users and password hashes. |
| `wallet-service` | Wallets, ledger, transfers, deposits, withdrawals, idempotency, outbox and bank reconciliation. | [WalletService][wallet], [WalletController][wallet-api], [BankGateway][gateway], [OutboxRelay][outbox], [AdminController][admin]; `wallet` database. |
| `bank-simulator` | External-bank substitute: delayed charges/payouts, callbacks and fault injection. | [BankController][bank-api]; transactions keyed by reference in memory, as required by the specification. |
| `notification-service` | Consume wallet events and maintain per-user notifications. | [EventConsumer][consumer], [NotificationController][notification-api]; `notification` database with notifications and processed event IDs. |
| `web` | Static frontend and edge proxy; no database. | [Customer SPA][app], [administration console][admin-ui], [API client][client], [Nginx routes][edge]. |

[Compose][compose] also starts PostgreSQL, Kafka, Prometheus, Grafana and Jaeger: **five application components plus five infrastructure containers**.

Wallet persistence is defined in [the wallet Flyway migration][wallet-schema]:

| Table | Purpose |
| --- | --- |
| `account` | Customer/system accounts, current balances and per-account entry sequences. |
| `ledger_entry` | Immutable signed entries, posting groups and balances after each entry. |
| `transfer` | Completed wallet-to-wallet transfers. |
| `operation` | Deposit/withdrawal state, bank reference, original allowance date and next attempt time. |
| `daily_usage` | Outgoing amount per wallet and UTC date. |
| `idempotency` | User/endpoint/key uniqueness, request hash and original successful response. |
| `outbox` | Committed event envelopes awaiting broker acknowledgement. |

## 4. Business rules

### 4.1 Money

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| MNY-1 | USD only; amounts are integer cents in APIs, events and storage. | [WalletService][wallet] emits `currency: USD`; Java `long` and PostgreSQL `bigint`; [JSON configuration][wallet-config] rejects fractional and quoted numeric amounts; [client `cents()`][client] converts decimal input without floating-point arithmetic. | Security; Review. |
| MNY-2 | Each transfer, deposit and withdrawal is 1–200,000 cents ($0.01–$2,000). | [WalletService.amount()][wallet] checks configured bounds; [request DTOs][wallet-api] reject null/nonpositive amounts. | Security; HTTP B6. |
| MNY-3 | Outgoing transfers and requested withdrawals total at most 500,000 cents per UTC day; failed withdrawals stop counting. | [WalletService.spend()/settle()][wallet] update `daily_usage` atomically. `operation.limit_day` allows a reversal to release the original date's allowance even after midnight. | HTTP F6/F14; JUnit daily-limit and cross-midnight reversal tests. |
| MNY-4 | Single-operation and daily limits come from configuration. | [WalletService][wallet] reads `wallet.limits.minimum`, `wallet.limits.maximum` and `wallet.limits.daily`. | Review; defaults exercised by Security and HTTP F6. |

### 4.2 Ledger

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| LED-1 | Balance changes use ledger entries; entries cannot be updated or deleted. | [WalletService.post()][wallet] updates balances and inserts entries together; [`immutable_ledger` trigger][wallet-schema] rejects ledger UPDATE/DELETE. | JUnit `databaseRejectsLedgerMutationAndUnbalancedPosting`; Review. |
| LED-2 | One account per wallet, plus migration-created `EXTERNAL_BANK` and `PAYOUT_HOLD`; customer APIs cannot use system accounts. | [Migration][wallet-schema] inserts both system accounts. Customer ownership queries use `user_id`; [transfer recipient checks][wallet] require account kind `WALLET`. | Review; integrity checks. |
| LED-3 | Every posting group sums to zero. | [WalletService.post()][wallet] checks the sum; the [deferred `check_posting` database trigger][wallet-schema] checks it again at commit. Posting rules are listed below. | JUnit mutation/balancing test; all integrity reports. |
| LED-4 | Each wallet entry stores `balanceAfter`. | [Posting code][wallet] stores `balance_after` with a monotonically increasing per-account `sequence`; [statement mapping][wallet] returns `balanceAfter`. | HTTP B4/B5; JUnit integrity and pagination tests. |
| LED-5 | INV-1 through INV-6 hold for committed data. | Posting/state/balance changes share a local transaction; [AdminController.integrity()][admin] checks all six from one repeatable-read snapshot. | HTTP F1 and final integrity report; JUnit `consistent()`. |

| Business event | Balanced entries |
| --- | --- |
| Transfer `x` from A to B | A `-x`; B `+x`. |
| Deposit succeeds | `EXTERNAL_BANK -x`; customer wallet `+x`. |
| Withdrawal requested | Customer wallet `-x`; `PAYOUT_HOLD +x`. |
| Withdrawal succeeds | `PAYOUT_HOLD -x`; `EXTERNAL_BANK +x`. |
| Withdrawal fails | `PAYOUT_HOLD -x`; customer wallet `+x`, classified as `WITHDRAWAL_REVERSAL`. |

The six checks in [AdminController.integrity()][admin] correspond directly to the specification:

| ID | Invariant | Implementation / evidence |
| --- | --- | --- |
| INV-1 | All entries sum to zero globally and within every posting. | Aggregate/grouped ledger queries; also enforced per posting by the deferred trigger. |
| INV-2 | Each reported account balance equals the sum of its entries. | Account-to-ledger aggregation compares the cached balance with the entry sum. |
| INV-3 | Wallet balances and `PAYOUT_HOLD` are nonnegative. | Account check constraint plus the integrity query; concurrent spending tests. |
| INV-4 | `PAYOUT_HOLD` equals all pending withdrawal amounts. | Compare the system account with `operation` rows of type `WITHDRAWAL`, status `PENDING`. |
| INV-5 | `EXTERNAL_BANK` equals succeeded withdrawals minus succeeded deposits. | Compare the system account with final bank-operation totals. |
| INV-6 | Each wallet's `balanceAfter` equals its previous balance plus the current entry. | SQL `lag()` over account/sequence; first previous balance is zero. |

### 4.3 Operation processing and terminal states

| Operation | Local transaction / bank behavior | State |
| --- | --- | --- |
| Transfer | Debit sender, credit receiver, record transfer, save response and event atomically. | Synchronous `COMPLETED`. |
| Deposit | Create the operation without crediting; the background worker submits/queries a bank `CHARGE`. | `PENDING` → `SUCCEEDED` or `FAILED`. |
| Withdrawal | Reserve funds in `PAYOUT_HOLD` when creating the operation; submit/query a bank `PAYOUT`; settle or reverse the reserve. | `PENDING` → `SUCCEEDED` or `FAILED`. |

[WalletService.settle()][wallet] rechecks state under database locks. The [terminal-operation trigger][wallet-schema] rejects changes to an already final deposit/withdrawal. Transfers have no cancellation/refund API.

## 5. Functional requirements

### 5.1 Authentication service

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| AUTH-1 | Unique 3–20-character lowercase/digit/underscore username; password 8–72 characters and at most 72 UTF-8 bytes; display name 1–50 characters. | [AuthController.Register/register()][auth-api] applies Bean Validation and a UTF-8 byte-length check; [user migration][auth-schema] enforces unique usernames. Display names must also be nonblank. | HTTP B2; Security; Review. |
| AUTH-2 | Store salted BCrypt or Argon2 hashes only. | [AuthSecurity.passwords()][auth-security] uses BCrypt with cost 12; [AppUser][auth-user] stores `password_hash`. | Review. |
| AUTH-3 | RS256 JWT, 30-minute lifetime, required identity/time/role claims. | [AuthController.login()][auth-api] sets `iss`, `sub`, `username`, `name`, `roles`, `iat`, `exp`; [AuthSecurity][auth-security] generates an RSA key pair and signs with RS256. | Security. |
| AUTH-4 | Publish JWKS; wallet and notification services validate locally rather than calling auth on every request. | [AuthController.jwks()][auth-api] exports public keys only; [ResourceSecurity.decoder()][resource-security] creates Nimbus JWKS-backed JWT decoders used by [wallet security][wallet-security] and [notification security][notification-security]. | Security for JWKS/authenticated calls; Review for decoder caching. |
| AUTH-5 | Roles USER/ADMIN; registrations receive USER; bootstrap admin from environment has both. | [AuthController.administrator()/register()][auth-api] and [AppUser.roleList()][auth-user]; credentials wired through [Compose][compose]. | HTTP B2/B7; Manual administration flow. |
| AUTH-6 | Failed login must not reveal whether a username exists. | [AuthController.login()][auth-api] uses a dummy BCrypt hash for unknown users and the same `INVALID_CREDENTIALS` message. | Review. |

### 5.2 Wallets and statements

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| WAL-1 | Open at most one wallet per user; repeated/concurrent calls return the existing wallet. | [WalletService.open()][wallet] uses `INSERT ... ON CONFLICT(user_id) DO NOTHING`, backed by [a unique constraint][wallet-schema]; 201 for creation, 200 for an existing wallet. | HTTP B2; Review for concurrent uniqueness. |
| WAL-2 | Copy username and display name from JWT without an auth lookup. | [WalletService.open()][wallet] reads `username` and `name` claims and persists the wallet profile. | Review. |
| WAL-3 | Return balance, pending-withdrawal reserve, daily limit and today's outgoing total. | [WalletService.wallet()][wallet] returns `balance`, `reserved`, `dailyLimit` and `sentToday` using a single query snapshot. | HTTP B3–B5/F6/F14; Manual home screen. |
| WAL-4 | Look up a recipient by username and return only wallet ID, username and display name. | [WalletService.lookup()][wallet] uses the [Accounts repository][accounts] and returns a restricted view. | HTTP B4/B6; Manual recipient lookup. |
| WAL-5 | Newest-first statement with type, signed amount, running balance, counterparty, note and business reference; filter by type. | [WalletService.entries()][wallet] orders by account sequence descending and maps all fields; [Cursors][cursors] supplies pagination. | HTTP B4/B5/F8/F14; JUnit pagination; Manual Activity page. |

Statement types are `DEPOSIT`, `TRANSFER_OUT`, `TRANSFER_IN`, `WITHDRAWAL` and `WITHDRAWAL_REVERSAL`.

### 5.3 Transfers

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| TRF-1 | Both balances, both entries and the transfer record commit in one transaction. | [WalletService.money()/transfer()/post()][wallet], executed by [Db.transaction()][transactions]. | HTTP B4/F1/F2; JUnit concurrent transfers. |
| TRF-2 | Reject missing recipient, self-transfer, insufficient funds or daily-limit overflow without changes. | [WalletService.transfer()/spend()][wallet] raise `RECIPIENT_NOT_FOUND`, `SAME_WALLET`, `INSUFFICIENT_FUNDS` or `DAILY_LIMIT_EXCEEDED`; the transaction rolls back. | HTTP B6/F2/F6; JUnit rejected-request rollback. |
| TRF-3 | Optional note, at most 140 characters, visible to both parties. | [Transfer DTO][wallet-api] validates length; [transfer/posting code][wallet] stores the note on the transfer and both wallet entries. | HTTP B4; Manual statement. |
| TRF-4 | Only sender and receiver can read a transfer. | [WalletService.transfer(user, id)][wallet] joins the caller's account to either side; other callers receive 404. | HTTP F7. |
| TRF-5 | Completed transfers are final; no cancellation or refund. | [Transfer creation][wallet] only writes `COMPLETED`; [schema constraint][wallet-schema] fixes that status; [controller][wallet-api] exposes create/read only. | Review. |

### 5.4 Deposits

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| DEP-1 | Create PENDING, return 202, and post no credit yet. | [WalletService.createOperation()][wallet] inserts a deposit without calling `post()`; [WalletController][wallet-api] returns the stored 202 response. | HTTP B3; JUnit original-PENDING replay. |
| DEP-2 | Submit a CHARGE using the deposit ID as reference. | [BankGateway.process()][gateway] queries that reference and submits `CHARGE` if the bank returns 404. | HTTP B3; Review. |
| DEP-3 | On bank success, credit once and finish SUCCEEDED; on failure, save reason and finish FAILED without posting. | [WalletService.settle()][wallet] locks/rechecks the operation, posts only successful deposits and stores final status/reason atomically. | HTTP F9; JUnit racing results; Review of the failure branch. |

### 5.5 Withdrawals

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| WDR-1 | Reserve funds and create PENDING atomically; return 202; enforce balance/daily limits. | [WalletService.createOperation()/spend()/post()][wallet] move wallet funds to hold within the money transaction. | HTTP B5/F13; JUnit reversal test. |
| WDR-2 | Submit a PAYOUT using the withdrawal ID as reference. | [BankGateway.process()][gateway] maps withdrawal operations to `PAYOUT`. | HTTP B5/F11. |
| WDR-3 | Success moves hold to bank; failure restores wallet and daily allowance. | [WalletService.settle()][wallet] posts settlement or reversal and updates the operation's original `limit_day` allowance. | HTTP F14; JUnit cross-midnight reversal. |
| WDR-4 | A customer cannot cancel a withdrawal. | [WalletController][wallet-api] exposes create/list/read, with no cancellation operation. | Review. |

### 5.6 Wallet administration

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| ADM-1 | Report INV-1–INV-6 from a consistent snapshot even while requests run. | [AdminController.integrity()][admin] uses read-only `REPEATABLE_READ`; each result has its invariant ID. | HTTP F1 and final integrity report; Review of isolation. |
| ADM-2 | Report pending counts/oldest age, outbox count/oldest age and bank circuit state. | [AdminController.status()][admin] aggregates persisted work and reads [BankGateway.state()][gateway]. | HTTP F15; Manual status panel. |
| ADM-3 | List all wallets with balances. | [AdminController.wallets()][admin] returns cursor-paginated wallet summaries, including reserved funds. | Manual administration flow; Review. |
| ADM-4 | Trigger reconciliation for every pending operation regardless of age. | [AdminController.reconcile()][admin] makes all pending rows eligible immediately; the shared worker picks them up on its next scan. | HTTP F12/F13; Review. |

### 5.7 Bank simulator

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| BNK-1 | Create a PENDING CHARGE/PAYOUT and settle after `settleDelayMs`. | [BankController.create()][bank-api] schedules a final result using the captured settings. | Bank; HTTP B3/B5. |
| BNK-2 | Reference-level idempotency; same type/amount returns existing transaction, conflict returns 409. | [BankController.create()][bank-api] uses atomic `ConcurrentHashMap.compute()` and returns `REFERENCE_CONFLICT` on mismatched parameters. | Bank. |
| BNK-3 | Query a transaction by reference; unknown reference returns 404. | [BankController.transaction()][bank-api]. | Bank; HTTP bank-recovery scenarios. |
| BNK-4 | Send the configured number of callbacks after settlement; no delivery-failure retry. | [BankController.webhooks()][bank-api] sends each configured copy once and logs delivery failures. | Bank; HTTP F9/F11. |
| BNK-5 | Authenticate bank transaction API requests with `X-Api-Key`. | Both transaction endpoints call [BankController.bank()][bank-api], which compares the configured key. | Bank. |
| BNK-6 | Change failure settings at runtime. | [BankController.config()][bank-api] GET/PUT; PUT replaces settings and omitted fields take defaults. [Admin UI][admin-ui] exposes the controls. | Bank; HTTP F9–F14; Manual presets. |

### 5.8 Notifications

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| NTF-1 | Consume `wallet.events` and create the specified per-recipient messages. | [EventConsumer.receive()/add()][consumer] formats USD with US grouping/two decimals; transfer creates sender and receiver messages; bank operations notify the owner. | HTTP B3–B5; Manual notifications; Review of templates. |
| NTF-2 | A repeated event creates each recipient's notification once. | [Consumer transaction][consumer] inserts `processed_event` before notifications; [migration][notification-schema] also makes `(event_id, user_id)` unique. | HTTP F16. |
| NTF-3 | Newest-first list, unread filter/count, mark one or all read. | [NotificationController][notification-api] and [Notifications repository][notification-repository], scoped by token subject. | Manual unread/read-all flow; HTTP ownership checks. |
| NTF-4 | Route an unparseable message's original key/value to `wallet.events.dlt`, then continue. | [EventConsumer.receive()][consumer] waits for DLT broker acknowledgement before acknowledging the bad input. | HTTP F17. |
| NTF-5 | Admin statistics count processed, duplicate and dead-lettered events from zero at startup. | [EventConsumer.stats()][consumer] exposes in-process Micrometer counters through the [admin endpoint][notification-api]. | HTTP F16/F17; Manual administration flow. |

## 6. API

### 6.1 Common conventions

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| API-1 | One configurable host port, `/api/v1`, UTF-8 JSON and UTC ISO-8601 timestamps. | [Compose][compose] publishes `HTTP_PORT`; [Nginx][edge] routes one origin. DTOs/maps use JSON and `Instant` timestamps; [Jackson configuration][wallet-config] writes dates as strings. | HTTP; Security; Review. |
| API-2 | IDs are strings. | UUIDs are stored/returned as strings by [wallet views][wallet], [auth views][auth-user], [notifications][notification-model] and [bank views][bank-api]. | Review; HTTP response assertions. |
| API-3 | Bearer JWT required except public routes; 401 for missing/invalid authentication and 403 for missing role. | [ResourceSecurity][resource-security] configures JWT role conversion and problem responses; service security chains define public/USER/ADMIN routes. | HTTP B7; Security. |
| API-4 | A caller reads only their resources; another user's resource is indistinguishable from an absent one: 404. | [Wallet ownership queries][wallet] and [notification repository predicates][notification-repository] use the authenticated subject. | HTTP F7. |
| API-5 | Newest-first cursor pages, default 20/max 100, `items`/`nextCursor`, validation errors, stable traversal during insertions. | [Cursors][cursors] validates/encodes boundaries; immutable sequence predicates implement wallet, operation, notification and administrator pages. | HTTP F8; JUnit pagination; Security. |
| API-6 | RFC 9457 problem fields plus `code`, `traceId`, validation field errors; unexpected errors hide implementation details. | [Problems][problems] handles Spring application/validation/security errors. Proxy-generated upstream failures have a separate scope noted under implementation choices. | Security; Review. |
| API-7 | Money-creation responses contain the resource `Location`. | [WalletService.money()][wallet] stores and returns `/api/v1/{endpoint}/{id}` with the response, including replays. | Review; HTTP money flows. |
| API-8 | Public OpenAPI and Swagger UI for each Spring service under `/docs/<name>/`. | [Service properties][wallet-config] configure springdoc paths; [Nginx][edge] forwards them and preserves the host port. Documentation links appear below. | Security; Bank; Manual. |
| API-9 | Preserve the specification's field names. | Explicit request records and view maps in [wallet][wallet], [auth][auth-api], [notifications][notification-model] and [bank][bank-api] retain names such as `balanceAfter`, `failureReason`, `nextCursor` and `referenceId`. | HTTP; Security; Review against the source specification. |

Edge routes are implemented in [`infra/nginx/default.conf`][edge]: `/` → SPA; `/api/v1/auth/**` → auth; `/api/v1/notifications` and descendants → notifications; other `/api/v1/**` → wallet; `/bank/admin/**` → bank; `/docs/<name>/**` → its service. Grafana and Jaeger are available at `/grafana/` and `/tracing/`.

For lists, use `limit` and `cursor`; the last page has `nextCursor: null`. Application errors use `application/problem+json`. Key error codes include:

| HTTP status | Codes |
| --- | --- |
| 400 | `VALIDATION_FAILED`, `IDEMPOTENCY_KEY_REQUIRED` |
| 401 | `UNAUTHENTICATED`, `INVALID_CREDENTIALS`, `INVALID_SIGNATURE` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND`, `WALLET_NOT_FOUND` |
| 409 | `USERNAME_TAKEN`, `REQUEST_IN_PROGRESS`, `REFERENCE_CONFLICT` |
| 422 | `RECIPIENT_NOT_FOUND`, `SAME_WALLET`, `INSUFFICIENT_FUNDS`, `DAILY_LIMIT_EXCEEDED`, `IDEMPOTENCY_KEY_REUSED` |
| 429 | `RATE_LIMITED` |
| 500 | `INTERNAL_ERROR` |
| 503 | Bank simulator unavailable; implementation code `BANK_DOWN`. |

### 6.2 Authentication endpoints

Implemented by [AuthController][auth-api].

| Method and path | Access | Request / result |
| --- | --- | --- |
| `POST /api/v1/auth/register` | Public | `username`, `password`, `displayName`; 201 user profile. |
| `POST /api/v1/auth/login` | Public | `username`, `password`; 200 `accessToken`, `tokenType`, `expiresIn`. |
| `GET /api/v1/auth/me` | USER | Caller ID, username, display name and roles. |
| `GET /.well-known/jwks.json` | Public | Public signing keys. |

### 6.3 Customer wallet endpoints

Implemented by [WalletController][wallet-api] and [WalletService][wallet]. Money POSTs require `Idempotency-Key`.

| Method and path | Access | Request / result |
| --- | --- | --- |
| `POST /api/v1/wallets` | USER | Open caller's wallet; 201 new / 200 existing. |
| `GET /api/v1/wallets/me` | USER | Wallet profile, balance, reserve and daily usage. |
| `GET /api/v1/wallets/lookup` | USER | Query `username`; restricted recipient profile. |
| `GET /api/v1/wallets/me/entries` | USER | Query `type`, `limit`, `cursor`; statement. |
| `POST /api/v1/transfers` | USER | `toWalletId`, `amount`, optional `note`; 201 completed transfer. |
| `GET /api/v1/transfers/{id}` | Sender/receiver | Transfer details. |
| `POST /api/v1/deposits` | USER | `amount`; 202 pending deposit. |
| `GET /api/v1/deposits/{id}` | Owner | Current deposit status. |
| `GET /api/v1/deposits` | USER | Query `status`, `limit`, `cursor`; caller's deposits. |
| `POST /api/v1/withdrawals` | USER | `amount`; 202 pending withdrawal with funds reserved. |
| `GET /api/v1/withdrawals/{id}` | Owner | Current withdrawal status. |
| `GET /api/v1/withdrawals` | USER | Query `status`, `limit`, `cursor`; caller's withdrawals. |

### 6.4 Wallet administration and internal API

Implemented by [AdminController][admin] and [WalletController.webhook()][wallet-api].

| Method and path | Access | Result |
| --- | --- | --- |
| `GET /api/v1/admin/integrity` | ADMIN | All six invariant results, overall status and account totals. |
| `GET /api/v1/admin/status` | ADMIN | Pending work, outbox backlog/ages and circuit state. |
| `GET /api/v1/admin/wallets` | ADMIN | Paginated wallet balances/reserves. |
| `POST /api/v1/admin/reconciliation` | ADMIN | 202; make all pending work eligible for the scanner. |
| `POST /internal/webhooks/bank` | HMAC signature | Apply/ignore an already applied result; 200. Invalid signature/time → 401; unknown reference → 404. |

The webhook is an **internal service endpoint**, not a browser-facing edge route.

### 6.5 Notification endpoints

Implemented by [NotificationController][notification-api].

| Method and path | Access | Result |
| --- | --- | --- |
| `GET /api/v1/notifications` | USER | Query `unreadOnly`, `limit`, `cursor`; caller's notifications. |
| `GET /api/v1/notifications/unread-count` | USER | Unread `count`. |
| `POST /api/v1/notifications/{id}/read` | Owner | 204; repeated marking is harmless. |
| `POST /api/v1/notifications/read-all` | USER | 204; mark caller's notifications read. |
| `GET /api/v1/notifications/admin/stats` | ADMIN | `eventsProcessed`, `duplicatesIgnored`, `deadLettered`. |

### 6.6 Bank endpoints and fault settings

Implemented by [BankController][bank-api].

| Method and path | Access | Request / result |
| --- | --- | --- |
| `POST /bank/v1/transactions` | API key; internal | `reference`, `type`, `amount`; 202 new / 200 replay / 409 conflict. |
| `GET /bank/v1/transactions/{reference}` | API key; internal | Current transaction or 404. |
| `GET /bank/admin/config` | Simulator control | Current settings. |
| `PUT /bank/admin/config` | Simulator control | Replace settings; omitted fields revert to defaults. |
| `GET /bank/admin/transactions` | Simulator control | All bank transactions, newest first. |
| `POST /bank/admin/reset` | Simulator control | 204; clear transactions and reset settings. |

As specified in section 6.6, bank administration has no authentication. It is exposed through the local, loopback-bound edge for the fault-injection console; this is distinct from the ADMIN-protected wallet/notification endpoints.

| Setting | Default | Behavior |
| --- | --- | --- |
| `down` | `false` | Transaction API returns 503 and creates nothing. |
| `responseDelayMs` | `50` | Delay before transaction API responses. |
| `hangRate` | `0` | Fraction of POSTs whose bank transaction proceeds but HTTP response is held for 30 seconds. |
| `settleDelayMs` | `500` | Delay before the final bank result. |
| `declineRate` | `0` | Fraction settling FAILED with reason `DECLINED`. |
| `webhookCopies` | `1` | Number of callback copies; zero disables callbacks. |

The callback uses `X-Bank-Timestamp` and `X-Bank-Signature`: lowercase hexadecimal HMAC-SHA256 over `timestamp + '.' + raw request body`, using the shared environment secret. [Signatures][signatures] implements signing/comparison; the [wallet webhook handler][wallet-api] checks freshness before applying the result.

### API documentation links

With the local stack running:

| Service | Swagger UI | OpenAPI JSON |
| --- | --- | --- |
| Auth | [Open](http://localhost:8080/docs/auth/index.html) | `/docs/auth/openapi` |
| Wallet | [Open](http://localhost:8080/docs/wallet/index.html) | `/docs/wallet/openapi` |
| Notifications | [Open](http://localhost:8080/docs/notifications/index.html) | `/docs/notifications/openapi` |
| Bank | [Open](http://localhost:8080/docs/bank/index.html) | `/docs/bank/openapi` |

## 7. Events

[WalletService.event()][wallet] creates JSON envelopes with `eventId`, `type`, `version: 1`, `occurredAt`, `aggregateId` and `payload`. [OutboxRelay][outbox] publishes to **`wallet.events`**, using the transfer/deposit/withdrawal ID as the Kafka key. [Topic configuration][topics] creates `wallet.events` and `wallet.events.dlt` with three partitions each.

| Event type | Publication point | Payload / notification recipients |
| --- | --- | --- |
| `transfer.completed` | Transfer transaction commits. | `transferId`, `amount`, `currency`, `note`, `from`, `to`; each party has wallet/user IDs and display name. Sender and receiver are notified. |
| `deposit.succeeded` / `deposit.failed` | Deposit reaches final state. | `depositId`, `walletId`, `userId`, `amount`, `currency`, `failureReason`; owner notified. |
| `withdrawal.requested` | Withdrawal and reserve are created. | `withdrawalId`, `walletId`, `userId`, `amount`, `currency`; owner notified. |
| `withdrawal.succeeded` / `withdrawal.failed` | Withdrawal reaches final state. | `withdrawalId`, `walletId`, `userId`, `amount`, `currency`, `failureReason`; owner notified. |

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| EVT-1 | Write event and business change in the same transaction; publish only committed events. | [WalletService.event()][wallet] inserts into `outbox` inside the money/settlement transaction; [relay][outbox] reads committed rows. | JUnit actual Kafka publication and rollback; HTTP F15. |
| EVT-2 | At-least-once delivery, per-aggregate order and at least three topic partitions. | [Relay][outbox] holds a transaction-scoped relay lock, sends in `seq` order, awaits acknowledgements and then marks sent. [Topics][topics] have three partitions; aggregate ID is the key. | HTTP F15/F16; Review of ordering and crash window. |
| EVT-3 | Kafka failure does not block money APIs; backlog publishes automatically after recovery. | Money transactions perform no Kafka calls; [OutboxRelay.publish()][outbox] retries retained rows independently. | HTTP F15. |
| EVT-4 | Unique event ID and consumer deduplication. | [Wallet event creation][wallet] generates UUIDs; [consumer][consumer] persists processed IDs atomically with notifications. | HTTP F16. |
| EVT-5 | Ignore unknown fields, event types and versions. | [EventConsumer.receive()][consumer] reads known JSON fields, skips unsupported types/versions and acknowledges them. | Review. |

Delivery is not claimed to be broker-level exactly once: a relay crash after publish but before its database commit can redeliver the same event. Persistent consumer deduplication makes its notification effect idempotent.

## 8. Non-functional requirements

### 8.1 Concurrency

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| CON-1 | Concurrent wallet operations are equivalent to a serial order; no lost updates. | [WalletService.lock()/post()][wallet] lock account rows and update ledger/balances atomically. | HTTP F1; JUnit 2,000-transfer stress test. |
| CON-2 | Balance check and debit are atomic; twenty $10 sends from $100 complete exactly ten. | [WalletService.spend()][wallet] runs with the sender locked in the same transaction as the posting. | HTTP F2; JUnit twenty-spender test. |
| CON-3 | Opposite-direction transfers avoid deadlocks; aborted transactions get at least three retries. | [Account locks][wallet] use a consistent sorted-ID order. [Db.transaction()][transactions] retries pessimistic-locking/serialization failures three times after the initial attempt. | HTTP F1; JUnit stress includes opposite directions; Review of retry branch. |
| CON-4 | Correctness cannot depend on a single JVM's locks/state. | Wallet serialization and key uniqueness use PostgreSQL row/advisory locks and constraints, not an in-memory wallet mutex. Worker concurrency limits are scheduling controls only. | Review. |
| CON-5 | Bank HTTP calls occur outside database transactions. | [BankGateway.pending()][gateway] commits its short claim transaction before submitting work to `process()`, which performs HTTP. | Review; HTTP slow/down-bank flows. |
| CON-6 | Database constraints enforce one wallet/user, one idempotency record/key and nonnegative wallet balance. | [Wallet migration][wallet-schema]: unique `user_id`, composite idempotency primary key and `nonnegative_balance` check. | JUnit concurrency/idempotency tests; Review. |

### 8.2 Idempotency

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| IDM-1 | All three money POSTs require a 1–64-character key. | [WalletController][wallet-api] passes the header to [WalletService.money()][wallet], which validates it. | Security. |
| IDM-2 | Scope by user/endpoint; same body replays original status/body and adds `Idempotent-Replayed: true`. | [money()][wallet] stores status, body and Location; replay does not execute the business supplier. A final deposit/withdrawal still replays its original PENDING response. | HTTP F3/F5; Security; JUnit original-response replay. |
| IDM-3 | Store successful 2xx responses only; rejected requests change nothing and can retry with the same key. | The [transaction wrapper][wallet] stores the response after successful work; exceptions roll back both work and any intermediate rows. | JUnit `failedRequestsRollbackAndDoNotStoreIdempotency`. |
| IDM-4 | Persist the response in the business transaction so response loss/restart cannot duplicate execution. | [money()][wallet] commits the response with ledger/state/outbox; replay reads persisted data. | HTTP F5; JUnit replay; Review of the after-commit crash window. |
| IDM-5 | Reuse with a different body returns 422 and executes nothing. | [money()][wallet] compares a SHA-256 hash of the serialized validated request DTO and raises `IDEMPOTENCY_KEY_REUSED`. | HTTP F4; JUnit changed-body rejection. |
| IDM-6 | An overlapping same-key request waits/replays or returns 409 with `Retry-After: 1`. | A [transaction-scoped advisory lock][wallet] returns `REQUEST_IN_PROGRESS` when unavailable; [Problems][problems] adds the header. | HTTP F3; JUnit concurrent identical keys; Manual diagnostics. |
| IDM-7 | Retain keys for at least 24 hours. | [Idempotency rows][wallet-schema] are durable and have no automatic deletion job. Current retention is indefinite. | Review. |

### 8.3 Bank integration and recovery

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| RES-1 | Deposit/withdrawal POSTs return before a slow bank and return 202 when it is down. | [Local creation][wallet] commits without calling the bank; [background scanner][gateway] owns submission. | HTTP F13 and baseline asynchronous flows; Review of slow-bank independence. |
| RES-2 | Use the operation ID as bank reference. | [BankGateway.process()][gateway] uses `operation.id` for both query and submission. | HTTP recovery scenarios; Review. |
| RES-3 | Default 3-second timeout, bounded randomized exponential retries and circuit breaker; retry pending work later. | [BankGateway constructor/pending()][gateway] configures JDK HTTP timeouts and Resilience4j: three attempts per retry run, exponential jitter and a circuit breaker. | HTTP F11/F13; Review of policy settings. |
| RES-4 | Timeout/connection error/5xx means unknown, not failed; query or retry the same reference. | [BankGateway.process()/pending()][gateway] query first, submit on 404 and retain PENDING after uncertain outcomes. | HTTP F11; Bank timeout test. |
| RES-5 | Only a final bank body completes work; never fail solely due to HTTP status or age; expose pending work. | [BankGateway.apply()][gateway] reads bank status; [WalletService.settle()][wallet] ignores PENDING; [admin status][admin] reports outstanding work. | HTTP F11/F13; Review. |
| RES-6 | Apply a bank result once despite duplicate/racing webhook and reconciliation paths. | Both paths call [WalletService.settle()][wallet], which locks accounts/operation and rechecks the current status. | HTTP F9/F12; JUnit concurrent settlement. |
| RES-7 | Reconcile operations older than 30 seconds within another 10 seconds; query bank and resubmit unknown references. | [BankGateway.pending()/process()][gateway] use a one-second scan and five-second persisted retry eligibility, including younger operations. This is an eager polling policy, rather than a separate 30-second-age job. | HTTP F11/F13; Review of scheduling. |
| RES-8 | After wallet-service is killed/restarted, pending work completes automatically without duplicate credit or lost reserve. | [Persisted operations][wallet-schema] remain eligible after restart; [scanner][gateway] resumes query/submission and shared settlement. | HTTP runner's additional `RES-8` crash/restart scenario. |
| RES-9 | Verify signature and timestamp freshness; duplicate final callback returns 200 without changes. | [WalletController.webhook()][wallet-api] verifies HMAC/freshness; [settle()][wallet] skips already-final work. | HTTP F9/F10; Signature test. |

The worker [recovery test][recovery-test] also verifies that database-claim failures do not leak its 64 scheduling slots: 65 consecutive simulated failures still attempt work.

### 8.4 Security

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| SEC-1 | Protect application APIs; validate signature, expiry and issuer. | [ResourceSecurity][resource-security], [AuthSecurity][auth-security], [WalletSecurity][wallet-security], [NotificationSecurity][notification-security]. | HTTP B7; Security; Review of issuer/expiry validators. |
| SEC-2 | Identity comes from JWT, and every private resource checks ownership. | Controllers take `Jwt.getSubject()`; [wallet queries][wallet] and [notification predicates][notification-repository] constrain the owner. | HTTP F7. |
| SEC-3 | Wallet/notification administrator endpoints require ADMIN. | [WalletSecurity][wallet-security] protects `/api/v1/admin/**`; [NotificationSecurity][notification-security] protects notification admin routes. | HTTP B7; Security; Manual admin console. |
| SEC-4 | Bank API key and signed webhooks authenticate the two directions. | [BankGateway][gateway] adds the key; [BankController][bank-api] verifies it; [Signatures][signatures] and [wallet webhook][wallet-api] sign/validate callbacks. | Bank; HTTP F10; Signature test. |
| SEC-5 | Server-side validation rejects invalid amounts and oversized fields. | [Request DTOs][wallet-api], [auth DTOs][auth-api], [amount bounds][wallet] and strict Jackson coercion settings. | Security; Bank configuration validation. |
| SEC-6 | Secrets from environment, not Git; provide `.env.example`. | [Environment template][env], [setup script][setup], [Compose][compose] and [Git ignore rules][gitignore]. Signing keys are generated at startup. | Review; publishing secret/exclusion checks recorded during delivery. |
| SEC-7 | Logs exclude passwords, tokens, API keys and signatures. | Explicit [business outcome logs][wallet], [bank delivery logs][bank-api] and [error handler][problems] log selected identifiers/status/class names instead of credentials/request bodies. | Review. |
| SEC-8 | Render user-entered text as text, not HTML. | [React customer UI][app] renders names/notes as text expressions; it does not inject user HTML. | Review; Manual statement/recipient display. |
| SEC-9 | Configurable five login attempts per username/minute; 429 and Retry-After thereafter. | [AuthController.login()][auth-api] tracks a configured username window in memory; [Problems][problems] returns `RATE_LIMITED` and Retry-After. | Security. |

### 8.5 Operations and observability

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| OPS-1 | Build/start the complete stack from a clone with `.env`; dependency health checks gate startup. | [Compose][compose], [Java Dockerfile][java-image], [web Dockerfile][web-image], [setup][setup]. | Recorded full-stack build and ten healthy containers; Manual/Compose `--wait`. |
| OPS-2 | Flyway/Liquibase owns schema changes; Hibernate does not create/update tables. | Flyway migrations in each persistent service; service properties set `spring.jpa.hibernate.ddl-auto=validate`. | JUnit starts a fresh PostgreSQL schema; Review. |
| OPS-3 | Liveness/readiness for each Spring service; readiness reflects its DB where present. | [Service properties][wallet-config] enable Actuator probe groups and DB readiness. | Recorded container health checks; Bank smoke. |
| OPS-4 | JSON logs with service/trace/span IDs and known user ID; money operations log ID/outcome. | Service properties enable Logstash JSON and a service field; Micrometer supplies trace context; [UserLogFilter][user-logs] adds principal ID; [WalletService.outcome()][wallet] logs after commit. | Manual log inspection; Review. |
| OPS-5 | Prometheus request/error/latency metrics plus business, pending, outbox, bank and notification metrics. | Actuator/Micrometer; [wallet outcome counters][wallet], [bank/pending/outbox gauges][gateway], [notification counters][consumer]; [Prometheus configuration][prometheus]. | Manual: four scrape targets up, metric/dashboard inspection. |
| OPS-6 | W3C HTTP trace propagation and backend export; one bank webhook trace includes bank and wallet spans. | Instrumented RestClient builders, [bank settlement observation][bank-api] and OTLP service configuration export to Jaeger. | Manual/API trace inspection recorded in [verification][verification]. |
| OPS-7 | Provision Grafana from repository files with all required views. | [Eight-panel dashboard][dashboard] and [provisioning][grafana-provision] cover request/error rate, p95, operation outcomes, pending counts/age, outbox and circuit state. | Manual Grafana login/dashboard; provisioned-dashboard inspection. |
| OPS-8 | Graceful request shutdown and committed processed Kafka offsets. | Service properties configure graceful shutdown; [consumer][consumer] commits its DB transaction before manual acknowledgement; [consumer configuration][notification-config] disables auto-commit. | Review. SIGKILL recovery is separately tested and is not a graceful-drain test. |
| OPS-9 | Every repository-built image runs non-root. | [Java image][java-image] runs as `wallet`; [web image][web-image] runs as UID 101. | Manual Docker runtime-user inspection. |

Operational interfaces: `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus` inside each Spring container; [Grafana](http://localhost:8080/grafana/) and [Jaeger](http://localhost:8080/tracing/) through the edge. Actuator endpoints are not publicly forwarded by Nginx.

## 9. Frontend

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| UI-1 | SPA served by `web` at `/`. | [React entry point][ui-main], [customer app][app], [web image][web-image] and [Nginx SPA fallback][edge]. | Manual browser flow. |
| UI-2 | Registration/login, wallet home, send, add/withdraw, activity and notification pages. | [App.tsx][app] implements these views, recipient confirmation, live operation status, statement balances, filters and cursor-based Load more. | Manual B2–B6 and notification read-all flow. |
| UI-3 | Administrator-only integrity/status/wallets/bank/diagnostics console and tool links; two-second status/wallet refresh. | [Admin.tsx][admin-ui] supplies the six checks, reconcile button, refreshed wallet pages, all seven bank presets, request replay/ten parallel copies and Swagger/Grafana/Jaeger links. | Manual admin checks/presets/diagnostics; server authorization tested separately. |
| UI-4 | New key for a new money action; retry the same action with the same key after network/409 errors. | [App.submit()][app] uses `crypto.randomUUID()` for new actions and retains `retry.current` for an uncertain in-dialog retry; [post()][client] sends the header. | Review; Manual diagnostics verify server replay behavior. |
| UI-5 | Pending status and new notifications appear within five seconds without reload. | [App effects][app] poll the operation every 1.5 seconds and wallet/activity/notifications every two seconds; [refreshPages()][client] refreshes loaded pages. | Manual deposit/withdrawal status and notification flow. |
| UI-6 | Friendly messages selected by server error code; backend enforces business rules. | [API error map][client] maps the specified codes; forms check input format, while [wallet service][wallet] enforces funds/recipient/limits. | Manual B6; HTTP B6 and Security. |
| UI-7 | Token in memory/sessionStorage; 401 returns to login. | [API client][client] reads sessionStorage, clears it on protected-route 401 and dispatches logout; [App][app] clears account state. | Manual login/account-switch and auth-restart behavior. |

The required administration presets are implemented with the specification's values:

| Preset | Settings |
| --- | --- |
| Normal | Defaults. |
| Slow | `responseDelayMs=2000`, `settleDelayMs=5000`. |
| Down | `down=true`. |
| Hang | `hangRate=1`, `webhookCopies=0`. |
| Decline | `declineRate=1`. |
| Duplicate webhooks | `webhookCopies=3`. |
| No webhooks | `webhookCopies=0`. |

For frontend development, from the repository root:

```sh
cd web
npm ci
npm run dev
```

Vite proxies API calls to the Compose edge at localhost:8080. For a production build, run `npm run build` in `web`.

## 10. Technology and constraints

| Specification area | Required / permitted | This repository |
| --- | --- | --- |
| Language/framework | Java 21, Spring Boot 3.4+, Maven or Gradle. | Java 21, Spring Boot 3.5.8, Maven multi-module build; [parent POM][pom]. |
| Persistence | PostgreSQL 16+, Spring Data JPA or Spring JDBC, Flyway or Liquibase. | PostgreSQL 16; JPA repositories for entity reads/CRUD and explicit Spring JDBC SQL for financial transactions; Flyway migrations. |
| Messaging | Kafka with Spring for Apache Kafka. | Kafka 3.9.1, Spring Kafka producer/consumer and three-partition topics. |
| Security | Spring Security; wallet/notification services are resource servers. | Spring Security OAuth 2 resource-server support, RS256 and Nimbus JWKS-backed validation. |
| Resilience | Resilience4j. | Resilience4j 2.3.0 in [BankGateway][gateway]. |
| API documentation | springdoc-openapi. | springdoc-openapi 2.8.14 generates OpenAPI and serves Swagger UI. These are complementary, not alternative tools. |
| Observability | Actuator, Micrometer, Prometheus, Grafana, OpenTelemetry tracing. | All included; Jaeger is the chosen tracing backend. |
| Tests | JUnit 5, Testcontainers for PostgreSQL and Kafka. | [JUnit wallet suite][junit], [recovery test][recovery-test], [signature test][signature-test]; HTTP/contract scripts add end-to-end coverage. |
| Delivery | Docker and Docker Compose. | Multi-stage, non-root images and a ten-container Compose deployment. |
| Frontend | SPA; no framework mandated. | Project choice: React 19, TypeScript, Vite, Ant Design and Nginx; [package manifest][ui-package]. |

| ID | Specification requirement | Implementation | Evidence |
| --- | --- | --- | --- |
| TEC-1 | Local transactions, outbox and idempotent operations; no XA/JTA/Seata. | [Db.transaction()][transactions], [WalletService.money()/event()][wallet], [OutboxRelay][outbox] and [consumer deduplication][consumer]. | Review; concurrency/failure acceptance cases. |
| TEC-2 | Only the specified services/infrastructure; no registry, configuration server or second broker. | [Compose][compose] defines the five application components and five infrastructure containers; DLT is a topic on the same Kafka broker. | Review; recorded deployment. |

## 11. Acceptance tests

| ID | Specification requirement | Implementation / evidence |
| --- | --- | --- |
| ACC-1 | Baseline B1–B7 succeed after the documented startup; B2–B6 are exercised through the frontend. | Compose health/startup verification; [HTTP runner][http] for B2–B7; recorded customer browser walkthrough for B2–B6. |
| ACC-2 | Every Full scenario is automated against PostgreSQL and Kafka, not in-memory database/broker substitutes. | [HTTP runner `--full`][http] targets the Compose stack; [JUnit suite][junit] uses PostgreSQL/Kafka Testcontainers. The bank alone intentionally uses memory, as specified. |

### 11.1 Baseline scenarios

| Case | Required scenario and expected result | Implementation points | Verification |
| --- | --- | --- | --- |
| B1 | Start the system; every container becomes healthy without extra initialization steps. | [Compose][compose], health checks, Flyway, admin bootstrap. | Recorded `docker compose up --build -d --wait`; [verification report][verification]. |
| B2 | Alice and Bob register, log in and each open one $0 wallet. | AUTH-1–AUTH-5; WAL-1. | HTTP B2 and browser. |
| B3 | Alice deposits $100: PENDING → SUCCEEDED, $100 balance, deposit entry, one notification. | DEP-1–DEP-3; LED-3; NTF-1. | HTTP B3 and browser. |
| B4 | Alice looks up Bob and sends $12.50 with a note: $87.50/$12.50 balances, matching statements and notifications. | WAL-4/WAL-5; TRF-1–TRF-4; NTF-1. | HTTP B4 and browser; Bob's incoming statement checked. |
| B5 | Alice withdraws $20: PENDING and reserved funds, then SUCCEEDED; balance $67.50 and two withdrawal notifications. | WDR-1–WDR-3; LED-3; NTF-1. | HTTP B5 and browser. |
| B6 | Insufficient funds, self-transfer and unknown username show their specified errors without balance changes. | TRF-2; WAL-4; UI-6. | HTTP B6 and browser. |
| B7 | Unauthenticated wallet read returns 401; Bob reading Alice's deposit returns 404. | API-3/API-4; SEC-1/SEC-2. | HTTP B7. |

Alice has **four** notifications after B3–B5: deposit succeeded, transfer sent, withdrawal requested and withdrawal succeeded. The browser walkthrough also checked read-all changing her unread count from four to zero.

### 11.2 Full scenarios

The runner labels the specification's numbered cases as **F1–F17**.

| Case | Required scenario / expected result | Requirement IDs | Automated implementation |
| --- | --- | --- | --- |
| F1 | 32 threads send 2,000 random transfers among 10 wallets, including opposite directions; no technical failures and all invariants hold. | CON-1, CON-3; INV-1–INV-6. | [HTTP F1][http]; JUnit `twoThousandConcurrentTransfersPreserveAllSixInvariants`. Both use a reproducible random seed. |
| F2 | Twenty concurrent 1,000-cent sends from 10,000 cents: exactly ten succeed, ten fail for insufficient funds, balance zero. | CON-2. | [HTTP F2][http]; JUnit `twentyRequestsSpendTheBalanceExactlyTenTimes`. |
| F3 | Ten simultaneous copies with the same key create one transfer; responses replay or report in progress. | IDM-2, IDM-6. | [HTTP F3][http]; JUnit `concurrentIdenticalKeysExecuteOneTransfer`. |
| F4 | Reuse a stored key with a different amount: 422 and no second transfer. | IDM-5. | [HTTP F4][http]; JUnit `aStoredKeyCannotBeReusedForAnotherBody`. |
| F5 | Repeat after a completed transfer's response is lost/ignored: replay header and no second debit. | IDM-4. | [HTTP F5][http] discards the original result and retries; JUnit replay assertions. It does not inject a TCP-level disconnect at a specific commit instruction. |
| F6 | Sequential/concurrent sends cannot exceed daily allowance; excess requests are rejected. | MNY-3. | [HTTP F6][http]; JUnit `dailyLimitIsAtomicAcrossConcurrentRequests`. |
| F7 | Read another user's transfer, deposit, withdrawal or notification: 404. | API-4. | [HTTP F7][http]. |
| F8 | Page through statements while adding entries: no duplicates or missing pre-existing entries. | API-5. | [HTTP F8][http]; JUnit `cursorPaginationDoesNotDuplicateOrLoseExistingEntries`. |
| F9 | Three success callbacks credit a deposit once. | RES-6, DEP-3. | [HTTP F9][http] configures three copies; JUnit racing settlement test adds concurrent-result coverage. |
| F10 | Wrong signature and a ten-minute-old timestamp: 401, no application of the result. | RES-9. | [HTTP F10][http] calls the internal webhook from a container; [signature unit test][signature-test]. |
| F11 | Bank settles a payout but hangs the response and sends no callback: no refund on timeout; reconciliation reaches SUCCEEDED. | RES-4, RES-7. | [HTTP F11][http], with `hangRate=1`, `webhookCopies=0`. |
| F12 | Webhook and reconciliation race to apply a result; apply it once. | RES-6. | [HTTP F12][http] combines callback delivery and parallel reconciliation triggers; JUnit `duplicateAndConcurrentBankResultsCreditOnce` directly races the common settlement path. |
| F13 | Request three withdrawals while bank is down: immediate 202s; all finish after recovery. | RES-1, RES-3. | [HTTP F13][http]. |
| F14 | Bank declines a payout: FAILED, reserve restored, reversal entry and released daily usage. | WDR-3, MNY-3. | [HTTP F14][http]; JUnit `withdrawalFailureRestoresFundsAndOriginalDayAllowance`. |
| F15 | Transfer while Kafka is stopped: API succeeds; after restart all outbox work publishes and notifications arrive. | EVT-1, EVT-3. | [HTTP F15][http]; JUnit `outboxActuallyPublishesCommittedEventsToKafka` additionally observes actual topic delivery. |
| F16 | Deliver the same event twice: one notification per recipient. | NTF-2. | [HTTP F16][http] republishes an existing envelope and checks duplicate counters. |
| F17 | Malformed input followed by a valid event: original key/value on DLT; valid event consumed. | NTF-4. | [HTTP F17][http] produces both messages and reads `wallet.events.dlt`. |

Additional tests cover requirements beyond those 17 cases:

| Test | Requirement / behavior |
| --- | --- |
| HTTP runner `RES-8` | Creates pending work during bank outage, SIGKILLs wallet-service, restarts it and verifies automatic final settlement and preserved funds. |
| JUnit `failedRequestsRollbackAndDoNotStoreIdempotency` | Failed operations leave no successful idempotency record. |
| JUnit `repeatedDepositReplaysTheOriginalPendingResponse` | Replaying after settlement preserves the original PENDING body. |
| JUnit `databaseRejectsLedgerMutationAndUnbalancedPosting` | Database-enforced immutable ledger and balanced postings. |
| [BankGatewayRecoveryTest][recovery-test] | Database claim failures do not exhaust worker scheduling capacity. |
| [SignaturesTest][signature-test] | Exact UTF-8 body, timestamp and shared secret determine the signature; tampering changes it. |
| [Security smoke suite][security] | Claim/JWKS contracts, UTF-8 password limit, invalid numeric types/bounds, key/cursor validation, authorization, rate limit and documentation origin. |
| [Bank smoke suite][bank-smoke] | Reference idempotency/conflict, callback signature/copies, failures, timeout settlement and reset. |

### Running the checks

Run these from the repository root. Backend checks need **Java 21, Maven and a running Docker daemon**. The frontend build additionally needs Node.js and npm.

```sh
# JUnit: 12 PostgreSQL/Kafka integration tests + 2 focused unit/regression tests
mvn -Dapi.version=1.44 test

# End-to-end checks against the running Compose stack
python3 scripts/acceptance.py
python3 scripts/acceptance.py --full
python3 scripts/security_smoke.py

# Standalone bank process / webhook-receiver check, after building its host JAR
mvn -pl bank-simulator -am package -DskipTests
python3 scripts/bank_smoke.py

# TypeScript and production frontend build
npm --prefix web ci
npm --prefix web run build
```

`-Dapi.version=1.44` provides compatibility between the project's Testcontainers 1.21 line and Docker Engine 29. The HTTP scripts accept `--url` for another edge port. `acceptance.py` accepts `DOCKER_BIN` through the environment; `bank_smoke.py` accepts `--java /path/to/java`.

The Full runner deliberately stops/starts Kafka and kills/restarts wallet-service. It restores normal bank settings and starts those services again in its cleanup. Run it against the local demo, not a shared environment. Test users and immutable transaction history remain in its database afterward.

### Recorded results

The [verification report][verification] records the 2026-11-29 local run and browser/operations checks. Retained outputs:

- [Full HTTP acceptance output][http-results].
- [Wallet JUnit summary][junit-results].
- [Worker-recovery JUnit summary][recovery-results].
- [Signature JUnit summary][signature-results].
- [Security/contract output][security-results].

These are recorded results, not a claim that merely reading this README reruns or revalidates the deployment.

## Configuration and implementation choices

### Configurable values

| Value | Default / source | Implementation |
| --- | --- | --- |
| Edge port | `HTTP_PORT=8080` in `.env`. | [Compose][compose] and [environment template][env]. |
| Database credentials | Generated `.env` values, separate service users/databases. | [Setup][setup], [database initialization][db-init], [Compose][compose]. |
| Administrator | `ADMIN_USERNAME`, `ADMIN_PASSWORD` from `.env`. | [Auth bootstrap][auth-api]. |
| Bank API/callback credentials | `BANK_API_KEY`, `BANK_WEBHOOK_SECRET`. | [Bank client][gateway], [bank API][bank-api], [webhook handler][wallet-api]. |
| Money limits | `wallet.limits.minimum=1`, `maximum=200000`, `daily=500000`. | [WalletService][wallet] Spring properties. |
| Login throttle | `wallet.login.max-attempts=5`, `wallet.login.window-seconds=60`. | [AuthController][auth-api] Spring properties. |
| Bank timeout | `wallet.bank.timeout-seconds=3`. | [BankGateway][gateway] Spring property. |
| Worker scan | `wallet.bank.scan-ms=1000`; initial delay `wallet.bank.initial-delay-ms=1000`. | [BankGateway][gateway] scheduler properties. |
| Outbox scan | `wallet.outbox.scan-ms=200`. | [OutboxRelay][outbox] scheduler property. |
| Fault injection | Runtime fields listed under section 6.6. | Bank GET/PUT config and [admin presets][admin-ui]. |

For custom Spring-property values, set the service's environment/properties in `compose.yaml` or its application configuration. Adding an arbitrary key to `.env` alone does not pass it into a container unless Compose references it. For example, add `WALLET_LIMITS_MAXIMUM: "100000"` to the wallet-service environment to change its single-operation maximum.

### Choices and verification boundaries

- **Reconciliation (RES-7):** the implementation checks eligible work every second and schedules another attempt five seconds later, including operations younger than 30 seconds. It does not implement a separate configurable 30-second minimum-age threshold. Manual reconciliation uses the same scanner, normally on its next scan. Worker concurrency is bounded at 64.
- **Retention (IDM-7):** idempotency records are kept indefinitely; no cleanup job currently removes them.
- **Key lifecycle (AUTH-3):** RSA keys regenerate when auth-service restarts, as permitted by the specification. Old access tokens then require a new login; the frontend handles the 401.
- **Error-format scope (API-6):** Spring application/security errors use the shared RFC 9457 formatter. Nginx-generated errors while an upstream is restarting are not normalized by that formatter; acceptance polling tolerates these temporary proxy responses.
- **Graceful shutdown (OPS-8):** Spring shutdown phases have a 20-second budget and Compose allows 25 seconds. Configuration and acknowledgement order were reviewed; the recorded SIGKILL test proves crash recovery, not completion of every possible long-running request during graceful draining.
- **Frontend retries (UI-4):** an uncertain action retains its key in the active dialog. Reloading the page does not restore an unfinished form/key. Session storage holds the access token, not a persistent queue of payment forms.
- **Throughput:** locking system accounts simplifies accounting and can serialize settlement traffic. The required concurrency checks validate correctness rather than an unspecified throughput SLA.
- **Demo storage:** the bank's state is intentionally in memory. Customer identities, wallet accounting and notification deduplication are persisted in their own databases.
- **Frontend delivery:** the recorded build has a bundle-size warning (about 1.1 MB uncompressed / 350 KB gzip). Code splitting remains an optimization.

Return to the [project overview][overview], or see [architecture and sequence diagrams][architecture] and the [verification report][verification].

<!-- Source and evidence references: repository-relative so they work on GitHub and in a clone. -->
[compose]: ../compose.yaml
[pom]: ../pom.xml
[env]: ../.env.example
[gitignore]: ../.gitignore
[setup]: ../scripts/setup.py
[java-image]: ../Dockerfile
[web-image]: ../web/Dockerfile
[edge]: ../infra/nginx/default.conf
[db-init]: ../infra/postgres/init.sh
[prometheus]: ../infra/prometheus/prometheus.yml
[dashboard]: ../infra/grafana/dashboards/wallet.json
[grafana-provision]: ../infra/grafana/provisioning/dashboards/default.yml
[wallet]: ../wallet-service/src/main/java/dev/wallet/core/WalletService.java
[wallet-api]: ../wallet-service/src/main/java/dev/wallet/core/WalletController.java
[wallet-schema]: ../wallet-service/src/main/resources/db/migration/V1__wallet.sql
[wallet-config]: ../wallet-service/src/main/resources/application.properties
[wallet-security]: ../wallet-service/src/main/java/dev/wallet/core/WalletSecurity.java
[accounts]: ../wallet-service/src/main/java/dev/wallet/core/Accounts.java
[transactions]: ../wallet-service/src/main/java/dev/wallet/core/Db.java
[gateway]: ../wallet-service/src/main/java/dev/wallet/core/BankGateway.java
[outbox]: ../wallet-service/src/main/java/dev/wallet/core/OutboxRelay.java
[admin]: ../wallet-service/src/main/java/dev/wallet/core/AdminController.java
[auth-api]: ../auth-service/src/main/java/dev/wallet/auth/AuthController.java
[auth-security]: ../auth-service/src/main/java/dev/wallet/auth/AuthSecurity.java
[auth-user]: ../auth-service/src/main/java/dev/wallet/auth/AppUser.java
[auth-schema]: ../auth-service/src/main/resources/db/migration/V1__users.sql
[resource-security]: ../common/src/main/java/dev/wallet/common/ResourceSecurity.java
[problems]: ../common/src/main/java/dev/wallet/common/Problems.java
[cursors]: ../common/src/main/java/dev/wallet/common/Cursors.java
[signatures]: ../common/src/main/java/dev/wallet/common/Signatures.java
[user-logs]: ../common/src/main/java/dev/wallet/common/UserLogFilter.java
[bank-api]: ../bank-simulator/src/main/java/dev/wallet/bank/BankController.java
[consumer]: ../notification-service/src/main/java/dev/wallet/notification/EventConsumer.java
[notification-api]: ../notification-service/src/main/java/dev/wallet/notification/NotificationController.java
[notification-repository]: ../notification-service/src/main/java/dev/wallet/notification/Notifications.java
[notification-model]: ../notification-service/src/main/java/dev/wallet/notification/Notification.java
[notification-schema]: ../notification-service/src/main/resources/db/migration/V1__notifications.sql
[notification-config]: ../notification-service/src/main/resources/application.properties
[notification-security]: ../notification-service/src/main/java/dev/wallet/notification/NotificationSecurity.java
[topics]: ../notification-service/src/main/java/dev/wallet/notification/KafkaConfiguration.java
[app]: ../web/src/App.tsx
[admin-ui]: ../web/src/Admin.tsx
[client]: ../web/src/api.ts
[ui-main]: ../web/src/main.tsx
[ui-package]: ../web/package.json
[http]: ../scripts/acceptance.py
[security]: ../scripts/security_smoke.py
[bank-smoke]: ../scripts/bank_smoke.py
[junit]: ../wallet-service/src/test/java/dev/wallet/core/WalletIntegrationTest.java
[recovery-test]: ../wallet-service/src/test/java/dev/wallet/core/BankGatewayRecoveryTest.java
[signature-test]: ../common/src/test/java/dev/wallet/common/SignaturesTest.java
[http-results]: ../docs/test-results/http-full.txt
[junit-results]: ../docs/test-results/junit-wallet.txt
[recovery-results]: ../docs/test-results/junit-bank-recovery.txt
[signature-results]: ../docs/test-results/junit-signatures.txt
[security-results]: ../docs/test-results/security-contract.txt
[architecture]: ../docs/architecture.md
[overview]: ../README.md
[verification]: ../docs/verification.md
