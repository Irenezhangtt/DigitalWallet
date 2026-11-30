# Field — Digital Wallet

A local, full-stack digital-wallet demo based on the provided microservice specification. Java 21 / Spring Boot, Maven, Spring Data JPA with explicit SQL for accounting, Flyway, PostgreSQL, Kafka, React / TypeScript / Ant Design, Nginx, Resilience4j, Prometheus, Grafana and Jaeger.

## Quick start

Prerequisite: running Docker Desktop (or Docker Engine + Compose). Ports: only the edge proxy's HTTP port is published.

```sh
git clone https://github.com/Irenezhangtt/DigitalWallet.git
cd DigitalWallet
python3 scripts/setup.py
docker compose up --build -d --wait
```

Open http://localhost:8080. Register two normal users, open their wallets, add money to one, then send money and withdraw. No real bank account or real money is involved.

Administrator username/password are in the generated, ignored `.env` file. Sign in with that account to access the admin console. Grafana uses ADMIN_USERNAME and GRAFANA_PASSWORD from the same file. Never commit `.env`. Alternatively, copy `.env.example` to `.env` and replace every placeholder before starting.

Initial builds download dependencies/images and take longer. On low-storage machines, reserve several GB for Docker and dependency caches. Keep the checkout in a locally available directory; macOS cloud-only/offloaded files cannot be used as Docker build inputs.

## Verification

The completed local verification passed 14 JUnit tests, all 17 Full HTTP scenarios plus restart recovery, the security/contract suite and customer/admin browser flows. All ten containers reported healthy. See [the detailed verification report](docs/verification.md) and [architecture/design](docs/architecture.md).

## Project layout

- `auth-service`: registration, JWT/JWKS, password hashing and login throttling.
- `wallet-service`: accounts, immutable double-entry ledger, transfers, deposit/withdrawal state machines, durable idempotency, outbox, reconciliation and administration.
- `bank-simulator`: in-memory idempotent bank transactions, signed webhooks and configurable failures.
- `notification-service`: Kafka consumer, persistent deduplication, notifications and DLT.
- `common`: HTTP errors, token security helpers, cursor handling and signatures; no shared domain entities.
- `web`: customer SPA and administration console.
- `infra`: isolated service databases, Nginx routing, metrics and provisioned Grafana dashboard.
- `docs/architecture.md`: ownership, schema, transactions, locks, state machines and recovery decisions.
- `docs/requirements.md`: implementation and validation traceability.

## Tests

Backend tests require Java 21, Maven and a running Docker daemon. PostgreSQL and Kafka tests use Testcontainers; they do not use H2 or in-memory broker substitutes.

```sh
mvn -Dapi.version=1.44 test
cd web
npm ci
npm run build
```

The bank simulator can also be checked independently of Docker after the Maven build:

```sh
python3 scripts/bank_smoke.py
```

Pass `--java /path/to/java` if needed. This starts its own bank process and local webhook receiver, verifies real HTTP behavior and signed callbacks, and stops its own process afterward.

After Compose is running, execute the HTTP acceptance suite:

```sh
python3 scripts/acceptance.py
python3 scripts/acceptance.py --full
python3 scripts/security_smoke.py
```

The Docker API override keeps Testcontainers 1.21 compatible with Docker Engine 29. The security smoke suite also checks strict JSON amount types, JWT/JWKS, rate limiting and Swagger server URLs.

The full suite creates isolated test users, sends 2,000 concurrent transfers, injects malformed/duplicate Kafka messages, stops and restarts Kafka, and kills/restarts wallet-service. Use it only against this local demo. It restores normal bank settings and starts Kafka/wallet-service again before exiting. Set DOCKER_BIN if Docker is not on PATH. Set --url if HTTP_PORT differs from 8080.

A test run leaves its test users and transaction history in the demo database, so the admin wallets list may contain many accounts. This is intentional: histories are immutable.

## API documentation and operations

- Auth: /docs/auth/index.html
- Wallet: /docs/wallet/index.html
- Notifications: /docs/notifications/index.html
- Bank: /docs/bank/index.html
- Grafana: /grafana/ (dashboard: Digital Wallet)
- Jaeger traces: /tracing/

OpenAPI JSON: /docs/{auth,wallet,notifications,bank}/openapi. Spring services expose internal /actuator/health/liveness, /actuator/health/readiness and /actuator/prometheus; these are not forwarded publicly by the edge proxy.

The bank administration API intentionally has no authentication, as specified by the assignment. This is a local demonstration, and the edge proxy publishes it for the fault-injection controls. Do not deploy it unchanged to an untrusted network.

Useful commands:

```sh
docker compose ps
docker compose logs -f wallet-service
docker compose restart wallet-service
docker compose down
```

`docker compose down` preserves data volumes. Deleting volumes is a separate destructive action; do that only when you intend to erase the demo's users, balances and history. Changing database passwords in `.env` does not change passwords already initialized in an existing volume.

## Frontend development

```sh
cd web
npm ci
npm run dev
```

Vite serves the frontend locally and proxies API requests to the Compose edge on localhost:8080. The production build is served by a non-root Nginx container. Tokens are kept in sessionStorage, user text is rendered as text, and retries of an uncertain money request preserve the same idempotency key.

## Demo scenarios

1. Register Alice and Bob; deposit $100 into Alice's wallet.
2. Send $12.50 to Bob, with a note; withdraw $20. Alice ends at $67.50, Bob at $12.50.
3. Sign in as administrator, open a wallet and make a money request. Use Diagnostics to replay it and send ten concurrent copies with the same key.
4. Use the bank presets: Duplicate webhooks, No webhooks, Down, Hang and Decline. Watch pending/reserved funds, reconciliation and the six integrity checks.
5. Open Grafana and Jaeger from the management console. Bank webhook traces include both the bank and wallet service spans.

## Deliberate tradeoffs

The bank's state is in memory, as required. Auth signing keys are generated at process startup, as permitted by the specification; restarting auth invalidates earlier access tokens, so sign in again. Idempotency records are retained indefinitely. Sorted database row locks favor correctness and reviewability; the two system accounts can become throughput bottlenecks at scale. This demo uses polling for live updates, not WebSockets.
