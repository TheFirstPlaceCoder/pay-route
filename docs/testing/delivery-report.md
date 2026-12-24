# PayRoute 0.1.0 delivery report

## Implementation

The gateway and both simulator processes build from one Java 21 target artifact. The simulators listen on distinct HTTP origins and store independent ledgers. The provisional Maven and Java namespace is `dev.payroute`.

| Area | Result | Main implementation |
| --- | --- | --- |
| Merchant API | Auto-capture, operation-scoped idempotency, merchant isolation, partial and full refunds, Problem Details | [PaymentApi](../../src/main/java/dev/payroute/http/PaymentApi.java), [Payments](../../src/main/java/dev/payroute/application/Payments.java) |
| Domain and routing | Exact minor units, immutable versioned policies, fee rounding, stable ranking and redacted audit | [Lifecycle](../../src/main/java/dev/payroute/domain/Lifecycle.java), [RoutingPolicy](../../src/main/java/dev/payroute/domain/RoutingPolicy.java), [RouteBook](../../src/main/java/dev/payroute/persistence/RouteBook.java) |
| Provider boundary | NorthPay and RiverPay wire mapping, bounded HTTP, circuit breakers, bulkheads, raw-body HMAC | [PaymentProvider](../../src/main/java/dev/payroute/provider/PaymentProvider.java), [HttpPaymentProvider](../../src/main/java/dev/payroute/provider/HttpPaymentProvider.java), [ProviderRegistry](../../src/main/java/dev/payroute/application/ProviderRegistry.java) |
| Recovery | Persisted provider keys, leased claims, fencing, evidence checks, controlled recheck, statement comparison | [WorkTransactions](../../src/main/java/dev/payroute/application/WorkTransactions.java), [Ledger](../../src/main/java/dev/payroute/persistence/Ledger.java), [Reconciliation](../../src/main/java/dev/payroute/application/Reconciliation.java) |
| Delivery | Transactional outbox with at-least-once Kafka sends and idempotent audit consumption | [EventStore](../../src/main/java/dev/payroute/persistence/EventStore.java), [KafkaEvents](../../src/main/java/dev/payroute/worker/KafkaEvents.java) |
| Provider simulators | Separate durable ledgers, HTTP faults, signed fixtures and statement discrepancy controls | [SimulatorLedger](../../src/main/java/dev/payroute/simulator/SimulatorLedger.java), [SimulatorHttp](../../src/main/java/dev/payroute/simulator/SimulatorHttp.java) |

## Automated verification

Executed on the local Windows workstation with Docker Engine 29.5.3, Docker Desktop 4.78.0, Compose 5.1.4, PostgreSQL 17 and Kafka 4.0.2. The Java 21 run used a fresh source copy. Each host command ran `mvnw.cmd -B clean verify` via [verify.ps1](../../scripts/verify.ps1).

| Command and environment | Unit | Integration and fault recovery | Failures / errors / skipped | Elapsed | Exit |
| --- | ---: | ---: | --- | ---: | ---: |
| `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/verify.ps1`, Oracle JDK 25.0.4.1 | 133 | 23 | 0 / 0 / 0 | 153.10 s | 0 |
| Same command, Oracle JDK 21.0.9, fresh source copy | 133 | 23 | 0 / 0 / 0 | 164.86 s | 0 |
| `docker compose -f compose.test.yaml up --build --exit-code-from verify`, Temurin 21.0.9 in Linux | 133 | 22 | 0 / 0 / 0 | 98.63 s | 0 |

The unprivileged container runner uses dedicated Compose dependencies. It excludes the single `host-broker` fault test by tag because it has no Docker socket. Both host runs include that test. The container run still tests Kafka outbox publication and replay with a real broker. The final cached-image run spent 82 seconds in Maven and 98.63 seconds overall. The cold-image run also passed and took 291.60 seconds overall.

The host runs include 50 simultaneous equivalent charges with one provider effect, ten simultaneous partial refunds with only three accepted, competing webhook and worker settlement, a real TCP reset, stale worker fencing, and restart recovery of charge and refund attempts. They also include a live Kafka pause and resume with successful outbox recovery. The integration rows count the concurrency and failure cases once within the Failsafe suites.

### Coverage

JaCoCo counts from the Java 25 run are shown below. The domain gate is 85% lines and 75% branches. Checkstyle and DocLint passed on both host JDKs.

| Scope | Line coverage | Branch coverage |
| --- | ---: | ---: |
| Full gateway and simulator bundle | 1,067 / 1,150 (92.78%) | 537 / 663 (81.00%) |
| Domain | 79 / 79 (100.00%) | 115 / 115 (100.00%) |
| Application package | 320 / 341 (93.84%) | 151 / 209 (72.25%) |
| Provider package | 184 / 206 (89.32%) | 117 / 146 (80.14%) |

The application figure includes unexercised defensive error paths and some alternative guard results. These percentages describe observed coverage under the suite. The [workflow](../../.github/workflows/verify.yaml) is configured for GitHub Actions. Remote CI status is NOT RUN.

OpenAPI validation passed with `swagger-cli validate docs/openapi.yaml`. Mermaid CLI 11.12.0 rendered all six [README diagrams](../../README.md#architecture). The two code images were rendered from the corresponding Java source and checked visually. [Quick start](../../README.md#quick-start), [test harness](../../tests/README.md), [ADRs](../adr), and [manual evidence](manual-verification.md) provide reproduction steps.

### Issues found during verification

An early test fixture used the application's fixed port. The final harness starts its test servers on ephemeral loopback ports. Initial Compose runs exposed a Kafka volume permission error and a heavyweight readiness check that timed out under local load. The final Kafka container mounts its writable data directory and checks the broker listener without spawning a JVM on each probe. Compose allows additional time for graceful Kafka and application shutdown.

The recovery run also exposed local circuit deferrals consuming the lookup budget. Valid provider pending responses and technical failures now have separate classifications, and deferrals preserve the remote lookup budget. The application scheduler and HTTP deadline timer use separate pools. The final host suite verifies these behaviors and recovery during a broker pause.

## Manual verification and load

Manual verification on the user's local Windows machine passed. A clean named Compose project brought up both providers, PostgreSQL, Kafka and the gateway. The walkthrough completed in 61.62 seconds with exit 0. The full-stack restart retained the original successful charge and its 3,000-minor-unit refund. The [manual verification table](manual-verification.md) records real response values and identifiers.

The load ran after the host and container suites on December 24, 2026 UTC. The workstation used an AMD Ryzen 7 7735H with eight cores and 16 logical processors. Docker Desktop exposed 16 CPUs and about 7.4 GiB to Linux containers. The gateway ran Temurin 21.0.13.1 with both simulators configured for 15 ms of fixed delay. The client used four concurrent operations, 16 warmup payments, and 120 measured payments.

```powershell
python scripts/sandbox.py load --count 120 --concurrency 4 --warmup 16
```

| Measure | Observed |
| --- | ---: |
| Throughput | 28.86 payments/s |
| End-to-end payment latency median | 134.15 ms |
| End-to-end payment latency p95 | 160.58 ms |
| End-to-end payment latency p99 | 186.30 ms |
| Mean routing decision time | 1.618 ms |
| Statuses | 120 SUCCEEDED, 0 UNKNOWN, 0 FAILED, 0 DECLINED |

End-to-end timing includes client HTTP and polling overhead. Routing latency is the gateway timer mean after subtracting the warmup counters. These are synthetic local measurements. The raw run outputs are available in the ignored `test-reports/` directory.

## Source notes

The three Russian comments explain concurrency decisions.

| Location | Comment | Reason for placement |
| --- | --- | --- |
| [Payments.java line 94](../../src/main/java/dev/payroute/application/Payments.java#L94) | Блокировка платежа сохраняет резерв возвратов при конкурирующих запросах с разными ключами | Explains why the payment row is locked before reading the remaining balance. |
| [WorkTransactions.java line 78](../../src/main/java/dev/payroute/application/WorkTransactions.java#L78) | Проверка fence под блокировкой не даёт опоздавшему воркеру перезаписать результат нового владельца | Explains the stale-owner race at the ownership check. |
| [WorkTransactions.java line 195](../../src/main/java/dev/payroute/application/WorkTransactions.java#L195) | Новый ключ допустим только после необратимого подтверждения, что прежний ключ уже не спишет деньги | Documents the evidence needed before creating an alternate provider key. |

The Java sources contain no humorous TODOs. The principal Javadoc contracts describe [the provider SPI](../../src/main/java/dev/payroute/provider/PaymentProvider.java), [exact money](../../src/main/java/dev/payroute/domain/Money.java), [lifecycle rules](../../src/main/java/dev/payroute/domain/Lifecycle.java), [routing](../../src/main/java/dev/payroute/domain/RoutingPolicy.java), [webhook signing](../../src/main/java/dev/payroute/provider/Signatures.java), and [fenced transactions](../../src/main/java/dev/payroute/application/WorkTransactions.java).

## Scope

The project runs with synthetic balances and sandbox credentials on a local Compose network. It models a single Kafka broker and one process per provider ledger. Duplicate delivery remains possible, and safe replay and fallback depend on the provider retaining its key and honoring its seal. Statement reports may show transient discrepancies while separate ledgers are advancing. Key rotation, historical retention, actual payment accounts, banking and PCI DSS scope are outside this sandbox. The distribution is prepared under Apache-2.0.
