# Requirement traceability

This file maps implemented code to the source specification. It is not a claim that every acceptance scenario has passed. See verification.md for the final passing results and practical limitations.

| Requirements | Implementation | Verification |
| --- | --- | --- |
| MNY-1..4 | bigint cents, configured limits, UTC daily_usage; WalletService | JUnit daily-limit and concurrent-spend tests; HTTP F2/F6/F14 |
| LED-1..5, INV-1..6 | Flyway immutable/balanced posting triggers, account sequence, WalletService.post; AdminController REPEATABLE_READ report | JUnit concurrency, mutation and reversal tests; admin checks after HTTP suite |
| AUTH-1..6 | AppUser, Users, AuthSecurity, AuthController | HTTP B2/B7; role and resource access checks |
| WAL-1..5 | Accounts repository, WalletService and WalletController | HTTP B2/B4/F8; JUnit pagination |
| TRF-1..5 | transactional transfer and ownership checks | HTTP B4/B6/F1..7; JUnit 2,000 transfers |
| DEP-1..3, WDR-1..4 | durable operation state machine, payout hold, shared settle method | HTTP B3/B5/F9..14; JUnit duplicate settlement and reversal |
| ADM-1..4 | AdminController | Admin console; HTTP integrity/reconciliation tests |
| BNK-1..6 | BankController and configuration presets | HTTP bank failure scenarios |
| NTF-1..5 | EventConsumer, processed_event, Notifications and controller | HTTP B7/F15..17 |
| API-1..9 | edge routing, resource-server security, Cursors, Problems, Location, springdoc | HTTP baseline/ownership/cursor checks; Swagger pages |
| EVT-1..5 | transactional outbox, ordered relay, three Kafka partitions, deduplicated consumer, unknown-type/version handling | JUnit real-Kafka publication; HTTP F15..17 |
| CON-1..6 | sorted PostgreSQL row locks, constraints and full transaction retry; no bank HTTP inside business transaction | JUnit 2,000 transfers / 20 spenders; HTTP F1/F2 |
| IDM-1..7 | transaction advisory lock + durable unique request/response record, indefinite retention | JUnit idempotency/rollback tests; HTTP F3..5 |
| RES-1..9 | database pending scanner, Resilience4j, query/resubmit, common settlement, signed webhooks | HTTP F9..13 and restart test; JUnit racing results |
| SEC-1..9 | Spring Security, ownership, input validation, env secrets, safe logs, React text, login throttling | HTTP B6/B7/F7/F10; signature test; review |
| OPS-1..3 | Compose health dependencies, Flyway, Actuator | clean build and health checks |
| OPS-4..7 | JSON logs, business gauges/counters, Micrometer OTel, bank observation, provisioned Grafana | operational inspection and dashboard/trace UI |
| OPS-8..9 | graceful shutdown and manual Kafka acknowledgement; non-root Dockerfiles | container configuration and restart scenario |
| UI-1..7 | React customer/admin SPA, request keys, two-second polling, error codes, sessionStorage | browser walkthrough; HTTP suite verifies underlying endpoints |
| TEC-1..2 | local transactions/outbox, required service topology | architecture and Compose review |
| ACC-1 | scripts/acceptance.py baseline; B2..B6 must additionally be walked through the browser | HTTP runner plus browser walkthrough |
| ACC-2 | scripts/acceptance.py --full, WalletIntegrationTest | real PostgreSQL/Kafka; run log recorded in verification.md |

## Demo decisions

- Reconciliation scans every second and rechecks pending operations every five seconds, including younger operations. This is stricter than the default requirement to recover operations older than 30 seconds within the next ten seconds.
- Idempotency records are never automatically deleted, satisfying minimum retention.
- Bank transaction data is in memory, as required. Wallet state and pending work are persisted.
- Account system rows may serialize settlement traffic. The concurrency acceptance target is correctness, not a throughput SLA.
