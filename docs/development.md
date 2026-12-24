# Development guide

The provisional Maven group and Java namespace are `dev.payroute`. Update both when a repository namespace is chosen. SQL lives in Flyway migrations and all repository calls use Spring JDBC. That keeps PostgreSQL-specific locking and guarded update predicates visible in their implementation.

## Build and debug

Use Java 21 or 25 and the Maven Wrapper. Import the repository as a Maven project. The entry point is `dev.payroute.PayRoute`. The default Spring profile starts the gateway. The `simulator` profile starts a provider process. Add `dev` or `test` to that profile only to enable the simulation controls. To debug integration traffic in an IDE, run `GatewayIT` with Docker running. It uses dynamically mapped infrastructure ports and ephemeral HTTP servers in the JVM.

Gateway configuration takes PostgreSQL and broker origins from `PAYROUTE_JDBC_URL` and `PAYROUTE_KAFKA`. Set `PAYROUTE_NORTH_URL`, `PAYROUTE_RIVER_URL`, the two merchant keys, the admin key, and both webhook secrets before running the gateway directly. The local database username defaults to `payroute` and its password comes from `PAYROUTE_DB_PASSWORD`. The application validates distinct sandbox credentials and the worker's lease and timeout hierarchy at startup. For Compose, use `.env.example` to see the default local ports.

Use Flyway successor migrations for new tables or constraints. Add a failing integration scenario before changing an idempotency boundary, a transaction boundary, a money invariant, or an outcome mapping. The application layer uses constructor injection and keeps provider I/O outside payment transactions. Read state from the primary operation records. Use the attempt and reconciliation records to explain that state.

## Extend routing or providers

Add a provider-specific implementation of `PaymentProvider`. Document which remote outcomes are irreversible and whether the same key is safe under overlapping submissions. Keep transport error mapping at the adapter boundary. Add that provider to the registry and to a new policy version. Default to UNKNOWN unless the adapter has an explicit supported outcome with matching evidence. Add real HTTP integration cases for new wire mappings and lost replies.

The administrator can read the active policy and replace it with `expectedVersion`, `strategy`, and `rules`. Two concurrent updates against the same base version compete for the same successor primary key. A failed publication returns HTTP 409. Accepted payments retain the ranking they used at intake.

## Simulator modes

Call `PUT /__control/mode/{mode}` with the sandbox `X-Control-Key` while the process has the simulator and dev or test profiles. Modes include `HEALTHY`, `DECLINE`, `SAFE_UNAVAILABLE`, `BEFORE_TIMEOUT`, `AFTER_TIMEOUT`, `AFTER_DISCONNECT`, `AMBIGUOUS_5XX`, `MALFORMED`, and `LOOKUP_UNAVAILABLE`. After-timeout and after-disconnect modes hold subsequent lookup evidence until the simulator mode is changed. The signed event endpoint can be used to deliver duplicate or reordered events. The fault mode is process-local and the idempotency ledger survives process restart.

`GET /__control/ledger` exposes redacted simulator entries and effect counters. `PUT /__control/statement/{fault}` alters reporting for discrepancy tests. The available values are `NONE`, `DUPLICATE`, `MISSING`, and `AMOUNT_MISMATCH`. `GET /__control/webhook/{requestId}/{eventId}` returns a signed raw JSON body, timestamp and signature ready for a POST to PayRoute. Optional query fields `timestamp`, `amount`, and `outcome` support negative tests. It is also possible to replay the returned body and headers unchanged.

## Key source contracts

- [PaymentProvider](../src/main/java/dev/payroute/provider/PaymentProvider.java) defines submit, lookup, statement and webhook evidence.
- [Money](../src/main/java/dev/payroute/domain/Money.java), [Lifecycle](../src/main/java/dev/payroute/domain/Lifecycle.java) and [RoutingPolicy](../src/main/java/dev/payroute/domain/RoutingPolicy.java) define the amount, transition and ranking rules.
- [Signatures](../src/main/java/dev/payroute/provider/Signatures.java) defines exact-body signing and timestamp verification.
- [WorkTransactions](../src/main/java/dev/payroute/application/WorkTransactions.java) describes committed ownership and late-result handling.
- [EventStore](../src/main/java/dev/payroute/persistence/EventStore.java) defines outbox ownership and consumer receipt semantics.
- [Reconciliation](../src/main/java/dev/payroute/application/Reconciliation.java) defines the read-only statement comparison.

Generate Javadoc with `./mvnw javadoc:javadoc` or `.\mvnw.cmd javadoc:javadoc`. Verification runs Checkstyle, generates Javadoc with DocLint, and checks the JaCoCo domain thresholds.
