# Digital Wallet Platform

A full-stack USD wallet demo built from the **Digital Wallet Platform: Requirements Specification**. It supports everyday payment flows while exploring the harder part of a wallet: keeping money correct when requests overlap, responses disappear, and dependencies fail. All banking is simulated; no real money moves.

## What the wallet does

Customers can register and log in, open a wallet, deposit from the simulated bank, find another customer and transfer money with a note, or withdraw back to the bank. The dashboard shows available and reserved funds, daily spending, transaction history, and deposit/withdrawal progress. A notification inbox reports payment outcomes and supports read/unread management.

Transfers complete immediately within the wallet database. Deposits and withdrawals are asynchronous: a deposit becomes spendable only after confirmed bank success; a withdrawal reserves funds immediately, then either completes or returns the funds on confirmed failure. The UI polls pending operations so their outcome appears without a page reload.

Administrators can check accounting integrity, inspect pending operations and event backlogs, trigger reconciliation, and simulate bank declines, outages, slow responses, and duplicate or missing callbacks. Prometheus, Grafana, and Jaeger expose service health, metrics, and traces for investigating these scenarios.

## How the design handles edge cases

**Concurrent spending and inconsistent balances.** Monetary values are integer cents. Each transfer updates both wallets, ledger entries, daily usage, and its event record in one PostgreSQL transaction. Account locks follow a consistent order, and retryable database conflicts retry the whole transaction. Competing requests cannot spend the same balance or bypass the daily limit. An immutable double-entry ledger and database constraints enforce balanced postings; an admin integrity check detects discrepancies between balances, entries, and pending reserves.

**Double-clicks, retries, and lost responses.** Money requests use a persistent idempotency key scoped to the user and endpoint. Repeating the same key and request returns the original successful response without another debit—even after a service restart. An overlapping request reports that processing is in progress; changing the payload under an already stored key is rejected. Failed transactions roll back without storing a successful response. This protection depends on reusing the original key; a new key represents a new payment.

**Bank timeouts and missing callbacks.** A timeout means the bank result is unknown, so it leaves the operation pending. The worker queries the bank and, if necessary, resubmits using the same reference, with bounded retries and a circuit breaker. Pending work is stored in PostgreSQL and resumes after wallet-service restarts. A withdrawal is refunded only on confirmed failure, preventing a timeout from both paying the recipient and returning the sender's money.

**Repeated results and failed withdrawals across midnight.** Signed callbacks and reconciliation share one settlement path. It locks the operation and checks its state before applying money changes, so duplicate callbacks or racing recovery jobs settle it once. Invalid signatures, stale callback timestamps, and mismatched references, types, or amounts are rejected. A failed withdrawal reverses its reserved funds and releases the allowance on the original UTC request date, even if failure arrives the next day.

**Kafka outages, duplicate events, and broken messages.** The payment and its outbox event commit together, so Kafka downtime delays notifications without blocking payment commits. The relay retries unpublished work after recovery. Delivery is at least once: a crash can produce duplicates, which the notification service suppresses by recording the event ID and notifications in one transaction before acknowledging it. Malformed messages go to a dead-letter topic; subsequent valid messages can still be processed.

**Invalid requests, unauthorized access, and changing history.** Validation rejects fractional or out-of-range amounts, self-transfers, insufficient funds, and excess daily spending. JWT and ownership checks isolate customers' records; another customer's resource returns 404. Cursor pagination keeps existing statement entries stable as new entries arrive. By default, each operation is $0.01–$2,000, and transfers plus requested withdrawals share a $5,000 UTC daily allowance; these limits are configurable.

## Architecture and stack

Nginx serves the **React / TypeScript / Ant Design** frontend and routes API requests to four **Java 21 / Spring Boot** services: authentication, wallet, bank simulator, and notifications. Authentication, wallet, and notifications each own a separate PostgreSQL database and database user. The wallet calls the bank over HTTP and publishes events through Kafka; notifications consume those events asynchronously.

Persistence uses **Spring Data JPA** for ordinary reads/CRUD and **JdbcTemplate** for explicit money transactions and locking, with **Flyway** migrations. **Resilience4j** handles bank-call resilience, **springdoc OpenAPI / Swagger UI** documents APIs, and **Micrometer / OpenTelemetry** supplies observability. Cross-service coordination uses durable state, reconciliation, and an outbox rather than distributed transactions. See the [architecture diagrams](docs/architecture.md) for details.

## Run locally

Install Docker with Compose and Python 3, then run:

```sh
git clone https://github.com/Irenezhangtt/DigitalWallet.git
cd DigitalWallet
python3 scripts/setup.py
docker compose up --build -d --wait
```

Open **http://localhost:8080**. Register two customers, open their wallets, deposit into one, then try a transfer and a withdrawal. For the admin console, use `ADMIN_USERNAME` and `ADMIN_PASSWORD` from the generated, Git-ignored `.env`. Grafana uses `ADMIN_USERNAME` and `GRAFANA_PASSWORD`.

```sh
docker compose logs -f wallet-service
docker compose down
```

`down` preserves database volumes. Change `HTTP_PORT` in `.env` if port 8080 is occupied. Existing database passwords are retained in their volumes; changing `.env` alone does not rotate them.

## Verification and further reading

Recorded verification includes **14 JUnit tests** against real PostgreSQL/Kafka where applicable, **all 17 Full HTTP acceptance scenarios**, wallet crash recovery, security checks, and customer/admin browser flows. The concurrency tests include 2,000 transfers across 32 threads and twenty requests competing for the same balance. Evidence and test limitations are in the [verification report](docs/verification.md); individual requirements and implementation links are in the [detailed mapping](docs/requirements.md).

With Java 21, Maven, and Docker available, run:

```sh
mvn -Dapi.version=1.44 test
python3 scripts/acceptance.py --full
python3 scripts/security_smoke.py
```

The Maven API-version override supports Docker Engine 29. HTTP checks target the running stack. The Full suite deliberately stops/restarts Kafka and kills/restarts wallet-service, so use a local demo instance.

## Demo boundaries

The bank intentionally stores its state in memory. Auth-service generates new signing keys on restart, requiring users to log in again. Payment retry keys survive within the active UI dialog but are not restored after a page reload. System-account locks favor accounting simplicity over settlement throughput; this demo demonstrates correctness under the tested failures, without a production availability or throughput guarantee.
