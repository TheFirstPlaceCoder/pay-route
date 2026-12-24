# Manual verification

**Result: PASS.** The final walkthrough exited 0 in 61.62 seconds. The smoke and recovery checks ran on the local Windows 11 workstation, build 26300, on December 24, 2026 UTC. Docker Desktop 4.78.0 ran Linux containers with Docker Engine 29.5.3 and Compose 5.1.4. The runtime image used Java 21.0.13.1. The 28080–28082 ports were available before the original sandbox startup. Procedure and outcomes are listed separately from automated Testcontainers results.

In PowerShell the walkthrough uses `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/smoke.ps1 --recovery`. The POSIX equivalent is `sh scripts/smoke.sh --recovery`. The script executes the documented HTTP requests and checks the provider ledgers. It uses the generated credentials from the local environment file.

| Step | Command or request | Expected | Observed | Result |
| --- | --- | --- | --- | --- |
| Setup | `python scripts/sandbox.py init` | Create private sandbox environment file | Generated credentials used by the local stack | PASS |
| Build | `docker compose build northpay` | Create the shared sandbox image | Docker built and tagged the image | PASS |
| Readiness | `docker compose up -d --wait` and `GET /actuator/health/readiness` | Gateway and both simulators ready | The three HTTP services reported UP | PASS |
| Charge | `POST /api/v1/payments`, then poll `GET /api/v1/payments/{id}` | Capture 10,000 USD minor units through NorthPay with policy v1 | SUCCEEDED, captured 10,000, ranked NorthPay first | PASS |
| Idempotency and scope | Repeat the POST with the same key, then change the amount, then GET using the other merchant | Original ID, HTTP 409, and HTTP 404 respectively | All three responses matched | PASS |
| Refund | `POST /api/v1/payments/{id}/refunds` with 3,000, replay, then try 7,001 with another key | Refund succeeds once, same ID on replay, 409 on excess | Refunded 3,000, reserved 0, excess returned 409 | PASS |
| Lost reply | Simulator `PUT /__control/mode/AFTER_TIMEOUT`, then charge | UNKNOWN locally with one booked NorthPay entry and no new RiverPay charge | UNKNOWN, NorthPay SUCCESS entry for the same attempt key, RiverPay delta 0 | PASS |
| Gateway restart | `docker compose restart gateway` while lookup is held | Payment remains UNKNOWN and its remote key persists | PayRoute reported UNKNOWN again after readiness | PASS |
| Lookup recovery | Simulator `PUT /__control/mode/HEALTHY`, then poll payment | SUCCEEDED through NorthPay with exactly one effect for the disputed attempt | Same request key and provider reference, RiverPay delta 0 | PASS |
| Safe fallback | Simulator `PUT /__control/mode/SAFE_UNAVAILABLE`, then charge | Prior key sealed before the RiverPay charge | Attempts were NOT_PROCESSED then SUCCEEDED, RiverPay delta 1 | PASS |
| Webhooks | `GET /__control/webhook/{requestId}/{eventId}` followed by three `POST /api/v1/webhooks/northpay` calls | Late signed event stale, exact replay duplicate, modified signature rejected | STALE, DUPLICATE, and HTTP 401 | PASS |
| Statement | Simulator `PUT /__control/statement/DUPLICATE` then `GET /api/v1/admin/reconciliation/statement/northpay` | Duplicate entry visible | DUPLICATE and RESOLVED rows | PASS |
| Kafka | `docker compose stop kafka`, create a charge, run `docker compose up -d --wait kafka` | Payment still settles and outbox catches up afterward | Three unpublished events during outage, three receipts after recovery | PASS |
| Full stack restart | `docker compose stop`, `docker compose up -d --wait --wait-timeout 120`, then `GET /api/v1/payments/{id}` | All services ready and the existing captured and refunded balances retained | SUCCEEDED with 3,000 minor units refunded after restart | PASS |
| Graceful stop | `docker compose stop` with the configured shutdown window, then inspect exit codes and run `docker compose down` | Processes receive SIGTERM and complete shutdown | Gateway, simulators and Kafka exited 143 after SIGTERM, PostgreSQL exited 0, stack removed | PASS |

One early boot attempt failed when the Kafka named volume mounted into a directory owned by root. The Compose file now uses the writable `/var/lib/kafka/data` directory in the upstream image. An early Linux build also exposed the Maven Wrapper's ZIP versus tarball checksum difference. Both archive paths now have independent verified checksums.

The final run used a fresh Compose project and recorded these synthetic identifiers.

- Normal charge `97dd54a5-eee9-4364-bd88-c9c26737d525` settled on NorthPay at `2026-12-24T22:24:34.506408Z`.
- Ambiguous charge `a711fd81-65c6-4332-b35c-3400f2704715` was UNKNOWN while NorthPay showed SUCCESS for request `81cb7a29-cbf4-4d1c-a818-3056875b051b`. After lookup, the same payment reported SUCCEEDED and reference `northpay-81cb7a29-cbf4-4d1c-a818-3056875b051b`.
- The signed late event returned `{"disposition":"STALE"}` and its exact replay returned `{"disposition":"DUPLICATE"}`. The altered signature returned HTTP 401.
- The durable Kafka backlog was three event rows. After the broker restarted, all three were published and had consumer receipts.

The machine-readable walkthrough output and startup logs are stored in ignored local `test-reports/` files. Raw signature values and environment credentials are excluded from this report.
