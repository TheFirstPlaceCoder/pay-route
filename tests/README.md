# Verification harness

The full host suite starts real PostgreSQL and Kafka via Testcontainers and real local Spring HTTP simulators. Java 21 and 25 share the same Java 21 compilation target. A running Docker engine is required for the host suite. The integration setup fails explicitly if Docker is unavailable.

| Check | POSIX | PowerShell |
| --- | --- | --- |
| Unit tests | `./mvnw test` | `.\mvnw.cmd test` |
| Full build, unit, PostgreSQL, Kafka, HTTP, concurrency, recovery, docs and coverage | `sh scripts/verify.sh` | `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/verify.ps1` |
| Select integration tests | `./mvnw -Dit.test=GatewayIT verify` | `.\mvnw.cmd '-Dit.test=GatewayIT' verify` |
| Running Compose smoke and Kafka recovery | `sh scripts/smoke.sh --recovery` | `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/smoke.ps1 --recovery` |
| Synthetic load on a ready Compose stack | `python3 scripts/sandbox.py load --count 120 --concurrency 4 --warmup 16` | `python scripts/sandbox.py load --count 120 --concurrency 4 --warmup 16` |

## Container runner

Generate the private sandbox environment file with `python3 scripts/sandbox.py init` or `python scripts/sandbox.py init` on Windows. Both shells then use the same commands from the repository root.

```sh
docker compose -f compose.test.yaml up --build --exit-code-from verify
docker compose -f compose.test.yaml down --volumes
```

The runner uses its own PostgreSQL, Kafka and ephemeral HTTP simulator processes. It publishes no host ports and has no mounted Docker socket. The runner omits the `host-broker` test, whose Docker pause and unpause require the host API. It still verifies live Kafka publishing, replay and consumer deduplication. Use the host suite for the full fault assertions. The runner returns a failing exit status if Maven verification fails.

Host script output goes to `test-reports/host/`. Container output goes to `test-reports/container/`. Plain Maven writes Surefire, Failsafe, JaCoCo and Javadoc results to `target/`. The GitHub Actions workflow prepares the same matrix and archives results even for a failed job.

## Scenarios

- Parameterized domain transitions, routing boundaries, fee rounding, refund limits, webhook timestamps, and provider error mapping.
- HTTP adapter and simulator interactions, malformed content, lost replies, provider seal, real same-key replay and merchant scoping.
- Fifty equal requests, ten simultaneous partial refunds, duplicate webhook delivery racing lookup, expired leases and obsolete worker results.
- Recovery from work committed before send and from a remote charge or refund recorded before local settlement. Simulator state and operation identity survive restart.
- Kafka broker pause or stop, durable outbox backlog, replay and consumer idempotency.
- Provider statement comparison against deliberately discrepant synthetic entries.

The load harness uses a closed loop with a bounded number of clients. It polls after acceptance until the first outcome and includes client HTTP and polling overhead in payment latency. Routing time comes from the server's timer delta after warmup. Use a quiet stack with a fixed simulator delay for reproducible numbers. See the [delivery report](../docs/testing/delivery-report.md) for measured results.
