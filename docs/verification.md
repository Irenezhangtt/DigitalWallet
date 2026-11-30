# Verification status

Date: 2026-11-29 (America/Los_Angeles). Final result: the local demo is running from the permanent workspace; all ten Compose containers are healthy, and the automated acceptance suites pass.

## Executed checks

| Check | Result |
| --- | --- |
| Maven Java 21 build of four services and shared code | Passed; test sources compile as well |
| JUnit / Testcontainers | 14 tests passed, 0 failures, 0 errors: 12 wallet PostgreSQL/Kafka integration tests plus 1 HMAC security test and 1 database-outage worker recovery test |
| Full HTTP acceptance suite | Baseline B2–B7, all 17 Full scenarios, additional SIGKILL/restart recovery, and final integrity report passed in one final run |
| Security/contract smoke suite | Passed: RS256 claims and public-only JWKS; UTF-8 password byte limit; strict integer cents; bounds and overflow; problem responses; key/cursor validation; PENDING response replay after completion; token/role rejection; login rate limit; Swagger server URLs |
| Standalone bank HTTP smoke suite | Passed: API key, reference idempotency, parameter conflict, three valid signed callbacks, outage, declined payout, configuration validation, settlement despite response timeout, reset |
| React / TypeScript production build | Passed |
| Docker Compose | Full build/start performed; all ten containers reported healthy |
| Browser customer flow | Registered Bob/Alice, opened wallets, deposited $100, sent $12.50 with note, withdrew $20; Alice $67.50, Bob $12.50; pending statuses updated without reload |
| Browser error cases | Insufficient funds, same wallet and nonexistent username displayed correct messages without changing balances |
| Browser notifications / account switching | Four Alice notifications observed; marking all read reduced unread count to zero; Bob showed only his incoming transfer |
| Browser administration | All six invariants consistent; response replay and ten parallel duplicate requests returned replay/progress statuses; Duplicate webhooks preset set copies to 3, Normal restored 1 |
| OpenAPI | Four generated specs reachable through the edge; server URLs correctly preserve http://localhost:8080 |
| Metrics | Prometheus reports all four Spring service targets up; Grafana has the provisioned eight-panel dashboard |
| Tracing | Jaeger contains all four service names; a verified trace includes both bank-simulator and wallet-service (six spans in the example) |
| Python scripts | Syntax compilation passed |
| Runtime deployment | Configuration bind mounts resolve to the permanent workspace; five project-built images use non-root users; all four Spring services emit an explicit service field in JSON logs |

The wallet tests include 32 threads performing 2,000 reproducibly random transfers, twenty competing spenders, concurrent identical idempotency keys, changed-body rejection, rollback without cached failures, concurrent daily limits, racing bank results, withdrawal reversal across UTC midnight, original response replay, cursor stability, immutable/balanced ledger constraints and actual Kafka publication.

The Full HTTP runner additionally demonstrates unavailable Kafka without API blocking, automatic backlog recovery, duplicate event suppression, original malformed key/value on the DLT, continuation after poison messages, webhook signatures, bank hangs/outages/declines and recovery after the wallet process is killed.

## Fixes found during verification

- Changed the web health-check target from localhost to 127.0.0.1 because the container's IPv6 localhost resolution did not reach its IPv4 Nginx listener.
- Corrected the baseline test's expected Alice notification count to four (deposit + transfer + withdrawal requested + withdrawal succeeded).
- Made restart polling tolerate temporary non-JSON proxy errors while the wallet upstream is unavailable.
- Restored a usable sign-out control on narrow screens and added accessible navigation labels.
- Cleared account-specific frontend state on sign-out and discarded stale responses after account/filter changes.
- Refreshed all loaded pages, including older pending operations and administrator wallet balances.
- Disabled Jackson scalar coercion so JSON strings such as "100" are rejected as amounts. The setting exists in application properties and Compose environment configuration.
- Preserved the incoming Host port through Nginx so Swagger's API calls use the actual edge origin.

- Released worker capacity after a database claim failure or rejected task submission; a regression test simulates 65 failures across the 64 worker slots.
- Disabled startup banners and added an explicit service field to each structured log event.

## Environment recovery

The first attempt was interrupted by low disk space, macOS offloading workspace files and Docker build storage becoming read-only. Source was recovered in an isolated local build directory and synchronized back to the project with checksum verification. Docker Desktop was restarted successfully, and existing demo volumes were retained.

Only exact build-cache records identified as created by this task were removed to recover storage. Existing unrelated images, containers, caches and user data were not pruned. Docker images and data volumes required by the running demo remain available.

Temporary build tools were kept in an isolated local tools directory rather than installed system-wide. The production demo is the Compose stack launched from the permanent workspace on port 8080; no Vite or standalone bank preview server is required. The initial verification did not change existing Git history; repository metadata was unavailable/offloaded during that attempt.

## Reproduce

```sh
python3 scripts/setup.py
docker compose up --build -d --wait
mvn -Dapi.version=1.44 test
python3 scripts/acceptance.py --full
python3 scripts/security_smoke.py
```

Docker API 1.44 is specified for compatibility between Testcontainers 1.21 and Docker Engine 29. The full suite deliberately stops Kafka and kills/restarts wallet-service; use it against this local demo only.

## Remaining practical limits

- The frontend build has an approximately 1.1 MB uncompressed / 350 KB gzip bundle-size warning. Code splitting is a future optimization.
- Signing keys regenerate when auth-service restarts, as permitted by the specification; existing tokens then require sign-in again. The frontend's 401-to-login behavior was observed during verification.
- Idempotency retention is indefinite. Bank state is intentionally in memory. System account locks favor simplicity over maximum settlement throughput.
- This is a local demo, not a public production deployment. Bank administration routes intentionally follow the specification's unauthenticated contract and are reachable only through the loopback-bound edge.
