# Digital Wallet Platform

> Deposit. Transfer. Withdraw. Keep money consistent through retries and failures.

A full-stack USD wallet demo based on the project design specification, with simulated banking.

## Product at a glance

- **Move money:** bank deposits, instant wallet transfers, and bank withdrawals.
- **Track money:** available/reserved balances, spending limits, and transaction history.
- **Stay informed:** pending-payment updates and a read/unread notification inbox.
- **Operate the system:** admin reconciliation, accounting checks, and bank fault simulation.

**Demo journey:** Alice deposits **$100** → sends Bob **$12.50** → withdraws **$20** → Alice has **$67.50**, Bob **$12.50**.

## Design highlights

- **Accountable money:** integer cents, immutable double-entry ledger, and database-enforced balanced postings.
- **Atomic payments:** balances, ledger, daily usage, idempotency responses, and events commit together.
- **Recoverable workflows:** durable pending operations, bank reconciliation, and transactional outbox.
- **Visible operations:** structured logs, Prometheus metrics, Grafana dashboards, and Jaeger traces.

**Core idea:** commit wallet changes atomically; recover external work from durable state.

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
