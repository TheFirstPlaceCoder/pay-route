# PayRoute

A sandbox payment orchestration service with configurable routing, safe failover, idempotent flows, provider reconciliation, and signed webhooks.

## What PayRoute is for

A checkout backend uses PayRoute as a single API for charging and refunding orders across payment providers. PayRoute selects an eligible provider, records each payment attempt, and gives the merchant a status to check. If a provider charges the customer and its reply is lost, PayRoute checks that provider for the outcome before deciding whether another provider can safely handle the payment.

You can try this workflow locally with NorthPay and RiverPay, two simulated providers with separate APIs and ledgers. Version 0.1.0 supports charges with automatic capture and full or partial refunds.

This project uses synthetic payment method tokens and test balances. Its scope excludes real card processing, PAN, CVV, real accounts, KYC, AML, bank licensing, and PCI DSS compliance.

### How to use it

1. Start the local stack with Docker Compose and run the walkthrough for your shell. [Quick start](#quick-start)
2. To make your own request, submit a payment with `POST /api/v1/payments`, a sandbox merchant credential, and an `Idempotency-Key`. HTTP `202 Accepted` returns a payment ID. Poll `GET /api/v1/payments/{id}` to see whether the charge succeeded. [Request examples](#api)
3. To refund a successful payment, send the refund amount and its own idempotency key to `POST /api/v1/payments/{id}/refunds`. Use the returned refund ID to check `GET /api/v1/refunds/{id}`.

### Expected result

| Scenario | What you should see |
| --- | --- |
| Charge USD 100.00 | With the default routing policy and both providers healthy, NorthPay processes the payment. It reaches `SUCCEEDED` with `capturedMinor: 10000`. |
| Repeat the same payment request | The same idempotency key and request body return the original payment ID. Changing the amount under that key returns HTTP `409 Conflict`. |
| Refund USD 30.00 | The refund reaches `SUCCEEDED`, and the payment shows `refundedMinor: 3000`. USD 70.00 remains available for refund. |
| Run the recovery walkthrough | After NorthPay charges and loses its reply, the payment shows `UNKNOWN` before lookup resolves it to `SUCCEEDED`. The provider ledgers show exactly one charge for that payment. A separate case demonstrates fallback to RiverPay after NorthPay confirms `NOT_PROCESSED`. |

See the results recorded during the local run. [Manual verification](docs/testing/manual-verification.md)

## Architecture

```mermaid
flowchart LR
    M[Sandbox merchant] -->|JSON HTTP| G[Spring MVC gateway]
    G -->|Acceptance and audit| P[(PostgreSQL)]
    W[Payment and reconciliation worker] -->|Claim and fence| P
    W -->|NorthPay adapter| N[NorthPay simulator]
    W -->|RiverPay adapter| R[RiverPay simulator]
    N --> NL[(NorthPay ledger)]
    R --> RL[(RiverPay ledger)]
    N -->|Signed webhook| G
    R -->|Signed webhook| G
    P -->|Leased outbox| O[Outbox publisher]
    O -->|At-least-once events| K[Kafka]
    K --> A[Audit consumer]
    A -->|Deduplicated receipts| P
```

### Normal charge

```mermaid
sequenceDiagram
    participant M as Merchant
    participant G as Gateway
    participant D as PostgreSQL
    participant W as Worker
    participant N as NorthPay
    M->>G: POST payment with Idempotency-Key
    G->>D: Commit payment, job, provider key, routing decision, and event
    G-->>M: 202 with payment ID
    W->>D: Commit claim, fence, and SENT state
    W->>N: POST charge with the persisted key
    N-->>W: Confirmed success with matched amount and reference
    W->>D: Lock owned job, commit SUCCEEDED and outbox
    M->>G: GET payment
    G-->>M: SUCCEEDED
```

### Ambiguous timeout

```mermaid
sequenceDiagram
    participant D as PostgreSQL
    participant W as Worker
    participant N as NorthPay
    participant R as RiverPay
    W->>D: Commit charge key and lease
    W->>N: Submit charge
    Note over N: Charge is booked
    N--xW: Response lost
    W->>D: Commit UNKNOWN and schedule lookup
    Note over W,R: RiverPay receives no charge
    W->>N: Look up the same key
    N-->>W: Confirmed success
    W->>D: Commit SUCCEEDED and outbox
```

### Safe fallback

```mermaid
sequenceDiagram
    participant D as PostgreSQL
    participant W as Worker
    participant N as NorthPay
    participant R as RiverPay
    W->>N: Submit using the NorthPay key
    N-->>W: Durable NOT_PROCESSED seal
    W->>D: Commit seal and new RiverPay key
    W->>D: Claim RiverPay attempt
    W->>R: Submit using the RiverPay key
    R-->>W: Confirmed success
    W->>D: Commit SUCCEEDED and outbox
```

### State machines

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> PROCESSING: durable submit preparation
    PROCESSING --> SUCCEEDED: confirmed capture
    PROCESSING --> DECLINED: business decline
    PROCESSING --> FAILED: sealed, no eligible alternative
    PROCESSING --> UNKNOWN: uncertain provider outcome
    UNKNOWN --> SUCCEEDED: matching provider evidence
    UNKNOWN --> DECLINED: confirmed decline
    UNKNOWN --> FAILED: sealed, no eligible alternative
    UNKNOWN --> PROCESSING: sealed key and eligible fallback
```

A fallback scheduled while a payment is already `PROCESSING` leaves the payment in that state and appends the new attempt to its history.

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> PROCESSING: durable submit preparation
    PROCESSING --> SUCCEEDED: confirmed refund, consume reserve
    PROCESSING --> FAILED: confirmed decline or seal, release reserve
    PROCESSING --> UNKNOWN: uncertain outcome, retain reserve
    UNKNOWN --> SUCCEEDED: matching evidence, consume reserve
    UNKNOWN --> FAILED: confirmed failure, release reserve
```

## Quick start

Use Docker with Compose, Python 3.10 or later, and JDK 21 or 25 for host Maven commands. The application targets Java 21. Maven Wrapper downloads the pinned Maven distribution and checks its checksum.

```sh
git clone https://github.com/TheFirstPlaceCoder/pay-route.git
cd pay-route
python3 scripts/sandbox.py init
docker compose build northpay
docker compose up -d --wait
sh scripts/smoke.sh --recovery
```

```powershell
git clone https://github.com/TheFirstPlaceCoder/pay-route.git
Set-Location pay-route
python scripts/sandbox.py init
docker compose build northpay
docker compose up -d --wait
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/smoke.ps1 --recovery
```

All three application processes use the image built by the `northpay` Compose service. `init` generates a private `.env` with independent local sandbox credentials and preserves an existing file. The gateway binds to `127.0.0.1:28080` and NorthPay and RiverPay bind to `28081` and `28082`. PostgreSQL and Kafka are reachable inside the Compose network. `.env.example` lists the available ports and simulator delay. Each app exposes `/actuator/health/readiness`. Use `docker compose ps` to inspect startup and `docker compose logs gateway` for the gateway log.

```sh
docker compose down
```

Compose retains the sandbox ledgers and event history by default. On a disposable PayRoute project, `docker compose down --volumes` removes its data. The smoke scenario creates new synthetic transactions each time. The `--recovery` option also restarts the gateway and temporarily stops Kafka.

## API

The JSON contract is in [OpenAPI](docs/openapi.yaml). Merchant calls use an `Authorization: Bearer` token from `PAYROUTE_DEMO_KEY` or `PAYROUTE_SECOND_KEY`. Read an individual variable from the generated file before calling the API.

```sh
demo_key=$(sed -n 's/^PAYROUTE_DEMO_KEY=//p' .env)
curl -fsS http://127.0.0.1:28080/api/v1/payments \
  -H "Authorization: Bearer $demo_key" \
  -H 'Idempotency-Key: quickstart-charge-1' \
  -H 'Content-Type: application/json' \
  --data '{"amountMinor":10000,"currency":"USD","paymentMethodToken":"tok_card_demo","merchantReference":"demo-order-1"}'
```

```powershell
$demoKey = ((Get-Content .env | Where-Object { $_ -like 'PAYROUTE_DEMO_KEY=*' }) -split '=', 2)[1]
$headers = @{ Authorization = "Bearer $demoKey"; 'Idempotency-Key' = 'quickstart-charge-1' }
$body = @{ amountMinor = 10000; currency = 'USD'; paymentMethodToken = 'tok_card_demo'; merchantReference = 'demo-order-1' }
$payment = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:28080/api/v1/payments -Headers $headers -ContentType 'application/json' -Body ($body | ConvertTo-Json)
Invoke-RestMethod -Uri "http://127.0.0.1:28080/api/v1/payments/$($payment.id)" -Headers $headers
```

A first accepted POST returns HTTP 202 and a `Location` header with the resource URL. Poll it until the state you need is visible. This is an excerpt from the [observed smoke response](docs/testing/manual-verification.md).

```json
{
  "amountMinor": 10000,
  "currency": "USD",
  "status": "SUCCEEDED",
  "provider": "northpay",
  "capturedMinor": 10000,
  "refundedMinor": 0,
  "reservedMinor": 0
}
```

| Method and route under `/api/v1` | Access | Behavior |
| --- | --- | --- |
| `POST /payments` | Merchant | Create an auto-capture payment |
| `GET /payments/{id}` | Merchant | Read current payment and refund balance |
| `GET /payments/{id}/attempts` | Merchant | Read redacted charge attempts and their routing audit |
| `POST /payments/{id}/refunds` | Merchant | Reserve a partial or full refund with `{"amountMinor":3000}` |
| `GET /refunds/{id}` | Merchant | Read refund status |
| `GET /providers` | Merchant | Read provider capabilities, active rules and observed charge health |
| `POST /webhooks/{provider}` | Provider signature | Validate and apply evidence or record a disposition |
| `GET /admin/routing` and `PUT /admin/routing` | Admin | Inspect or publish the next policy version |
| `GET /admin/reconciliation/cases` | Admin | Read recent unresolved and resolved evidence disputes |
| `GET /admin/reconciliation/pending` | Admin | Inspect unknown charges or refunds and their retry schedule |
| `POST /admin/reconciliation/{attempt}/recheck` | Admin | Reschedule lookup for an UNKNOWN attempt |
| `GET /admin/reconciliation/statement/{provider}` | Admin | Compare the provider statement with local attempts |

Both money POSTs require an `Idempotency-Key` of 1 to 128 ASCII letters, digits, dots, underscores, colons, or hyphens. A replay returns the same ID and the latest state. A changed payload under the same merchant, operation and key returns HTTP 409. Merchant references are descriptive and may repeat. A foreign or missing resource returns HTTP 404. An ineligible operation returns HTTP 422 and a refund above the available capture returns HTTP 409. Errors use Problem Details. Synthetic payment method tokens have the form `tok_card_<value>` or `tok_wallet_<value>`. The currency must use uppercase ISO 4217 with defined minor units. Provider rules further limit eligible currencies and amounts.

## Engineering decisions

### Safe failover and durable ownership

![Settlement and safe-fallback branch from WorkTransactions](docs/assets/code/safe-fallback.png)

A sealed provider key can never become a charge at that provider. An unanswered request, ambiguous 5xx, and malformed response all stay tied to the original provider. The job fence gives concurrent webhooks and retried workers one serialized settlement path. See [WorkTransactions](src/main/java/dev/payroute/application/WorkTransactions.java) and [the failover ADR](docs/adr/0002-safe-fallback.md).

![Atomic refund reservation from Payments](docs/assets/code/refund-reserve.png)

The payment row lock serializes independent refund keys. The reserved balance remains allocated while the refund is unresolved. On a confirmed outcome, the same database transaction records the refund and updates the balance. See [Payments](src/main/java/dev/payroute/application/Payments.java) and [the reservation ADR](docs/adr/0005-refund-reserve.md).

### Provider outcomes

| Evidence | Action |
| --- | --- |
| Matching confirmed success | Apply capture or refund and retain the provider reference |
| Confirmed business decline | End the payment as DECLINED or mark the refund FAILED |
| Confirmed NOT_PROCESSED seal | Charge may use the next eligible provider. A refund fails and releases its reserve |
| Lookup ABSENT | Reuse the original request ID at the same provider if its idempotency guarantee permits it |
| Valid provider response still pending | Keep UNKNOWN and schedule lookup. This evidence does not trip the circuit |
| Open circuit or full bulkhead | Defer without spending the remote lookup budget |
| Timeout, disconnected transport, ambiguous HTTP status or invalid body | Mark UNKNOWN and schedule same-provider status lookup |
| Recovery budget exhausted | Keep UNKNOWN and open a case. Admin can request another lookup |
| Authenticated stale or duplicate webhook | Record the disposition, leaving settled state intact |

NorthPay and RiverPay have different paths, header names, field names, operation names and outcome codes. NorthPay uses HTTP 503 with its explicit matching seal for safe unavailability. RiverPay uses HTTP 409 with its own seal code. An ordinary 503 is ambiguous. Provider identity, request ID, operation, exact amount, currency and original reference for refunds must match stored work.

### Routing and webhook security

Routing first filters by enabled flag, method, currency and inclusive amount limits. It then puts locally healthy providers first, applies priority or fee order, and breaks exact ties by stable provider ID. Fee calculation rounds fractional minor units up and adds the configured fixed charge. Health includes observed charge calls, in-flight count and confirmed successes from the current process. Charging, refunding and each kind of lookup use separate circuit breakers and bulkheads. Provider business declines do not count as connection failures. Policy updates use an expected version and apply to newly accepted payments. A payment's captured ranking is reused if an eligible fallback is later needed.

Webhook timestamps are ASCII epoch seconds within an inclusive five-minute window. The input to HMAC-SHA256 is `ASCII(timestamp) || "." || raw_body`. Send the signature as lowercase hex in `X-PayRoute-Signature` and the timestamp in `X-PayRoute-Timestamp`. The body is limited to 16 KiB and authenticated before parsing. Provider and event ID form the deduplication key. An authenticated retry returns `DUPLICATE`, while a reused ID with different content returns HTTP 409. Each provider has a separate secret.

## Development and verification

The gateway uses one Maven artifact with code boundaries for [domain](src/main/java/dev/payroute/domain), [application](src/main/java/dev/payroute/application), [provider SPI and adapters](src/main/java/dev/payroute/provider), [PostgreSQL](src/main/java/dev/payroute/persistence), [HTTP](src/main/java/dev/payroute/http), [workers](src/main/java/dev/payroute/worker) and [simulators](src/main/java/dev/payroute/simulator). See the [development guide](docs/development.md) for runtime configuration, adding a provider and migration conventions.

Run `./mvnw clean verify` on POSIX or `.\mvnw.cmd clean verify` in PowerShell against a running Docker engine. The [test guide](tests/README.md) covers the container runner, concurrency, failure injection and the bounded synthetic load profile. See the [delivery report](docs/testing/delivery-report.md) and [manual verification](docs/testing/manual-verification.md) for observed outcomes and environment details.

### Reliability and limits

PostgreSQL is the source of truth for merchant-visible state. Provider simulators keep one file-backed ledger per process and persist an idempotency outcome before sending a reply. Their snapshot writes are suitable for a local, single-process-per-ledger demo. Circuit state and metrics are process-local. Statement comparisons use two independently read snapshots, so an in-flight payment can appear as an open discrepancy until both sides settle. Reporting and recheck never issue compensation or let an administrator set success.

Kafka delivery is at least once. A publisher crash after a broker acknowledgment can replay an event. The audit consumer deduplicates by event ID and only records an audit receipt. The broker uses a single local node. There is no claimed end-to-end exactly-once guarantee or guarantee beyond the provider's idempotency, lookup and sealing contract. Local credentials and plaintext Compose networking are designed for the sandbox. The sandbox has no automated retention, key rotation, customer identity, manual capture, or void workflow.

See the [ADRs](docs/adr) for detailed trade-offs, [contribution guidance](CONTRIBUTING.md) for bug reports, [security guidance](SECURITY.md), and the [changelog](CHANGELOG.md). Released under the [Apache License 2.0](LICENSE).
