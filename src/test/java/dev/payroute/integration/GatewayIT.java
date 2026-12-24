package dev.payroute.integration;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;

import dev.payroute.application.ProviderRegistry;
import dev.payroute.application.WorkTransactions;
import dev.payroute.persistence.StoreModels.Work;

import static dev.payroute.integration.SandboxFixture.ADMIN;
import static dev.payroute.integration.SandboxFixture.DEMO;
import static dev.payroute.integration.SandboxFixture.SECOND;
import static dev.payroute.integration.SandboxFixture.id;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayIT {
	private static final String CHARGE_EFFECTS = "chargeEffects";
	private static final String REFUND_EFFECTS = "refundEffects";
	private static final String DISPUTED = "UNKNOWN";
	private static final String SUCCEEDED = "SUCCEEDED";

	@TempDir
	static Path data;
	private static PostgreSQLContainer<?> postgres;
	private static KafkaContainer kafka;
	private static SandboxFixture sandbox;

	@BeforeAll
	static void startDependencies() {
		String external = System.getenv("PAYROUTE_TEST_DB");
		if (external != null) {
			sandbox = new SandboxFixture(data, external, required("PAYROUTE_TEST_DB_USER"), required("PAYROUTE_TEST_DB_PASSWORD"),
					required("PAYROUTE_TEST_KAFKA"));
		} else {
			postgres = new PostgreSQLContainer<>("postgres:17-alpine");
			kafka = new KafkaContainer("apache/kafka:4.0.2");
			try {
				Startables.deepStart(postgres, kafka).join();
			} catch (RuntimeException ex) {
				throw new IllegalStateException("Full verification requires a running Docker engine for PostgreSQL and Kafka Testcontainers", ex);
			}
			sandbox = new SandboxFixture(data, postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), kafka.getBootstrapServers());
		}
		sandbox.start();
	}

	@AfterAll
	static void closeDependencies() {
		try {
			if (sandbox != null) {
				sandbox.close();
			}
		} finally {
			if (kafka != null) {
				kafka.close();
			}
			if (postgres != null) {
				postgres.close();
			}
		}
	}

	@BeforeEach
	void shouldResetSimulatorFaults() {
		sandbox.mode(true, "HEALTHY");
		sandbox.mode(false, "HEALTHY");
		sandbox.control(true, "PUT", "/statement/NONE");
	}

	@Test
	@Order(1)
	void shouldChargeOnceForFiftyConcurrentRequestsAndRejectPayloadConflict() throws Exception {
		String key = key("same-charge");
		long before = sandbox.effects(true, CHARGE_EFFECTS);

		var results = concurrent(50, () -> id(sandbox.submit(key, 10_000, 202)));
		assertEquals(1, results.stream().distinct().count());
		UUID payment = results.getFirst();
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);

		assertEquals(1, count("SELECT count(*) FROM payments WHERE id=?", payment));
		assertEquals(1, count("SELECT count(*) FROM attempts a JOIN jobs j ON a.job_id=j.id WHERE j.payment_id=?", payment));
		assertEquals(before + 1, sandbox.effects(true, CHARGE_EFFECTS));
		assertEquals(409, sandbox.submit(key, 10_001, 409).path("status").asInt());
		sandbox.api("GET", "/payments/" + payment, null, 404, SECOND, null);
		sandbox.api("GET", "/payments/" + payment + "/attempts", null, 404, SECOND, null);
		sandbox.api("POST", "/payments/" + payment + "/refunds", Map.of("amountMinor", 1), 404, SECOND, key("foreign"));
		assertFalse(sandbox.pay(payment).has("methodToken"));
	}

	@Test
	@Order(2)
	void shouldReserveAtMostTheCaptureForTenConcurrentPartialRefunds() throws Exception {
		UUID payment = captured(10_000);
		long before = sandbox.effects(true, REFUND_EFFECTS);

		List<JsonNode> results = concurrent(10, () -> sandbox.refund(payment, key("partial"), 3000, 0));
		var accepted = results.stream().filter(result -> result.has("id")).map(SandboxFixture::id).toList();

		assertEquals(3, accepted.size());
		assertEquals(7, results.stream().filter(result -> result.path("status").asInt(-1) == 409).count());
		accepted.forEach(refund -> sandbox.waitStatus(() -> sandbox.refund(refund), SUCCEEDED));
		JsonNode balance = sandbox.pay(payment);
		assertEquals(9_000, balance.path("refundedMinor").asLong());
		assertEquals(0, balance.path("reservedMinor").asLong());
		assertEquals(before + 3, sandbox.effects(true, REFUND_EFFECTS));
		sandbox.api("GET", "/refunds/" + accepted.getFirst(), null, 404, SECOND, null);
	}

	@Test
	@Order(3)
	void shouldKeepUnknownRefundReservedAndReleaseOnlyAfterConfirmedFailure() {
		UUID payment = captured(1000);
		sandbox.mode(true, "BEFORE_TIMEOUT");
		String refundKey = key("refund-before-timeout");
		UUID refund = id(sandbox.refund(payment, refundKey, 700, 202));
		sandbox.waitStatus(() -> sandbox.refund(refund), DISPUTED);

		assertEquals(700, sandbox.pay(payment).path("reservedMinor").asLong());
		assertEquals(refund, id(sandbox.refund(payment, refundKey, 700, 202)));
		sandbox.refund(payment, refundKey, 701, 409);
		sandbox.refund(payment, key("too-much"), 301, 409);

		sandbox.mode(true, "DECLINE");
		sandbox.waitStatus(() -> sandbox.refund(refund), "FAILED");

		assertEquals(0, sandbox.pay(payment).path("reservedMinor").asLong());
		assertEquals(0, sandbox.pay(payment).path("refundedMinor").asLong());
	}

	@ParameterizedTest
	@ValueSource(strings = {"AFTER_TIMEOUT", "AFTER_DISCONNECT"})
	@Order(4)
	void shouldReconcileAfterLostReplyWithoutChargingTheAlternative(String mode) {
		long north = sandbox.effects(true, CHARGE_EFFECTS);
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.mode(true, mode);

		UUID payment = id(sandbox.submit(key(mode.toLowerCase(java.util.Locale.ROOT)), 10000, 202));
		sandbox.waitStatus(() -> sandbox.pay(payment), DISPUTED);

		assertEquals(north + 1, sandbox.effects(true, CHARGE_EFFECTS));
		assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
		assertEquals("UNKNOWN", sandbox.attempt(payment, 0).path("attempt").path("state").asText());

		sandbox.mode(true, "HEALTHY");
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);

		assertEquals(north + 1, sandbox.effects(true, CHARGE_EFFECTS));
		assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
	}

	@Test
	@Order(5)
	void shouldFailOverOnlyWhenProviderSealsThePriorRequestKey() {
		long north = sandbox.effects(true, CHARGE_EFFECTS);
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.mode(true, "SAFE_UNAVAILABLE");

		UUID payment = id(sandbox.submit(key("sealed"), 1500, 202));
		assertEquals("riverpay", sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED).path("provider").asText());
		assertEquals("NOT_PROCESSED", sandbox.attempt(payment, 0).path("attempt").path("state").asText());
		assertEquals("SEALED_PRIOR_ATTEMPT", sandbox.attempt(payment, 1).path("routing").path("reason").asText());
		assertEquals(north, sandbox.effects(true, CHARGE_EFFECTS));
		assertEquals(river + 1, sandbox.effects(false, CHARGE_EFFECTS));
	}

	@Test
	@Order(6)
	void shouldStopOnBusinessDeclineInsteadOfTryingTheAlternative() {
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.mode(true, "DECLINE");

		UUID payment = id(sandbox.submit(key("decline"), 123, 202));
		sandbox.waitStatus(() -> sandbox.pay(payment), "DECLINED");

		assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
		assertEquals(1, count("SELECT count(*) FROM attempts a JOIN jobs j ON a.job_id=j.id WHERE j.payment_id=?", payment));
	}

	@Test
	@Order(7)
	void shouldPauseUnknownAttemptsWithoutLookupAndRecheckOnlyFromEvidence() {
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.mode(true, "AFTER_DISCONNECT");

		UUID payment = id(sandbox.submit(key("paused"), 222, 202));
		sandbox.waitStatus(() -> sandbox.pay(payment), DISPUTED);
		UUID attempt = id(sandbox.attempt(payment, 0).path("attempt"));

		await().atMost(Duration.ofSeconds(15)).until(() -> count("SELECT count(*) FROM reconciliation_cases WHERE attempt_id=?", attempt) == 1);
		assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
		assertEquals(DISPUTED, sandbox.pay(payment).path("status").asText());
		var pending = sandbox.api("GET", "/admin/reconciliation/pending", null, 200, ADMIN, null);
		assertTrue(pending.toString().contains(attempt.toString()));
		sandbox.api("GET", "/admin/reconciliation/cases", null, 401, DEMO, null);
		assertTrue(sandbox.api("GET", "/admin/reconciliation/cases", null, 200, ADMIN, null).toString().contains(attempt.toString()));

		sandbox.mode(true, "HEALTHY");
		sandbox.api("POST", "/admin/reconciliation/" + attempt + "/recheck", null, 202, ADMIN, null);
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);

		assertEquals(1, count("SELECT count(*) FROM reconciliation_cases WHERE attempt_id=? AND resolved_at IS NOT NULL", attempt));
	}

	@Test
	@Order(8)
	void shouldValidateAndAtomicallyDeduplicateWebhooksAgainstWorkerLookup() throws Exception {
		long north = sandbox.effects(true, CHARGE_EFFECTS);
		sandbox.mode(true, "AFTER_TIMEOUT");

		UUID payment = id(sandbox.submit(key("webhook"), 999, 202));
		sandbox.waitStatus(() -> sandbox.pay(payment), DISPUTED);
		UUID attempt = id(sandbox.attempt(payment, 0).path("attempt"));
		String eventId = key("confirmed");
		var event = sandbox.event(attempt, eventId);

		sandbox.webhook(event, "0".repeat(64), 401);
		sandbox.webhook(sandbox.event(attempt, key("expired") + "?timestamp=1"), null, 401);
		var mismatch = sandbox.event(attempt, key("mismatch") + "?amount=998");
		assertEquals("MISMATCH", sandbox.webhook(mismatch, null, 200).path("disposition").asText());
		assertEquals(DISPUTED, sandbox.pay(payment).path("status").asText());

		String timestamp = Long.toString(Instant.now().getEpochSecond());
		String unmatched = event.path("body").asText().replace(attempt.toString(), UUID.randomUUID().toString()).replace(eventId, key("unknown"));
		assertEquals("UNMATCHED", sandbox.webhookRaw(unmatched, timestamp, 200).path("disposition").asText());
		sandbox.webhookRaw("{broken", timestamp, 400);
		sandbox.webhookRaw("x".repeat(16_385), timestamp, 413);

		sandbox.mode(true, "HEALTHY");
		var deliveries = concurrent(12, () -> sandbox.webhook(event, null, 200).path("disposition").asText());
		assertEquals(11, deliveries.stream().filter("DUPLICATE"::equals).count());
		assertTrue(deliveries.stream().anyMatch(result -> result.equals("APPLIED") || result.equals("STALE")));
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);

		assertEquals(1, count("SELECT count(*) FROM webhook_events WHERE event_id=?", eventId));
		assertEquals(1, count("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND payload->>'status'='SUCCEEDED'", payment));
		assertEquals("STALE", sandbox.webhook(sandbox.event(attempt, key("late") + "?outcome=DECLINED"), null, 200).path("disposition").asText());
		sandbox.webhook(sandbox.event(attempt, eventId + "?amount=998"), null, 409);
		assertEquals(north + 1, sandbox.effects(true, CHARGE_EFFECTS));
	}

	@ParameterizedTest
	@ValueSource(strings = {"AMBIGUOUS_5XX", "MALFORMED"})
	@Order(9)
	void shouldTreatAmbiguousServerErrorsAndMalformedResponsesAsUncertain(String fault) {
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.mode(true, fault);

		UUID payment = id(sandbox.submit(key("bad-response"), 420, 202));
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);

		assertEquals(1, count("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND payload->>'status'='UNKNOWN'", payment));
		assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
	}

	@Test
	@Order(10)
	void shouldApplyVersionedCostPolicyAndRestoreItWithoutRestart() {
		var current = sandbox.api("GET", "/admin/routing", null, 200, ADMIN, null);
		long version = current.path("version").asLong();
		var newPolicy = Map.of("expectedVersion", version, "strategy", "COST", "rules", current.path("rules"));

		assertEquals(version + 1, sandbox.api("PUT", "/admin/routing", newPolicy, 200, ADMIN, null).path("version").asLong());
		sandbox.api("PUT", "/admin/routing", newPolicy, 409, ADMIN, null);
		try {
			UUID payment = captured(10_000);
			assertEquals("riverpay", sandbox.pay(payment).path("provider").asText());
			assertEquals(version + 1, sandbox.attempt(payment, 0).path("routing").path("policyVersion").asLong());
		} finally {
			sandbox.api("PUT", "/admin/routing", Map.of("expectedVersion", version + 1, "strategy", "PRIORITY",
					"rules", current.path("rules")), 200, ADMIN, null);
		}
	}

	@Test
	@Order(11)
	void shouldIgnoreStaleWorkerAndRecoverDurableChargeAndRefundAfterRestart() {
		UUID original = captured(2_000);
		long chargeEffects = sandbox.effects(true, CHARGE_EFFECTS);
		long refundEffects = sandbox.effects(true, REFUND_EFFECTS);

		sandbox.startGateway(false);
		UUID payment = id(sandbox.submit(key("crashed-charge"), 101, 202));
		var stale = prepare();
		assertEquals(payment, stale.job().paymentId());
		var firstEvidence = sandbox.bean(ProviderRegistry.class).submit(stale.attempt().provider(), stale.command());
		assertEquals("SUCCESS", firstEvidence.outcome().name());
		assertEquals("PROCESSING", sandbox.pay(payment).path("status").asText());

		expireLease(stale.job().id());
		var next = prepare();
		assertEquals(stale.attempt().id(), next.attempt().id());
		assertTrue(next.job().fence() > stale.job().fence());
		assertFalse(sandbox.bean(WorkTransactions.class).complete(stale, firstEvidence));

		UUID refund = id(sandbox.refund(original, key("crashed-refund"), 700, 202));
		var refundWork = prepare();
		assertEquals(refund, refundWork.job().refundId());
		assertEquals("SUCCESS", sandbox.bean(ProviderRegistry.class).submit(refundWork.attempt().provider(), refundWork.command()).outcome().name());
		assertEquals(700, sandbox.pay(original).path("reservedMinor").asInt());

		expireLease(refundWork.job().id());
		expireLease(next.job().id());
		sandbox.restartNorth();
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);
		sandbox.waitStatus(() -> sandbox.refund(refund), SUCCEEDED);

		assertEquals(chargeEffects + 1, sandbox.effects(true, CHARGE_EFFECTS));
		assertEquals(refundEffects + 1, sandbox.effects(true, REFUND_EFFECTS));
		assertEquals(700, sandbox.pay(original).path("refundedMinor").asInt());
	}

	@Test
	@Order(12)
	void shouldReplaySameProviderKeyWhenLookupIsAbsentAfterWorkerStopsBeforeNetwork() {
		long effects = sandbox.effects(true, CHARGE_EFFECTS);

		sandbox.startGateway(false);
		UUID payment = id(sandbox.submit(key("before-network"), 999, 202));
		var prepared = prepare();
		expireLease(prepared.job().id());

		sandbox.startGateway(true);
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);

		assertEquals(prepared.attempt().id(), id(sandbox.attempt(payment, 0).path("attempt")));
		assertEquals(effects + 1, sandbox.effects(true, CHARGE_EFFECTS));
	}

	@Test
	@Order(13)
	void shouldReturnExistingProviderEffectForRepeatedWireRequests() {
		long north = sandbox.effects(true, CHARGE_EFFECTS);
		String id = UUID.randomUUID().toString();
		var body = Map.of("paymentId", UUID.randomUUID(), "amountMinor", 350, "currency", "USD", "token", "tok_card_wire");
		var first = sandbox.nativeNorth("POST", "/v1/charges", body, id, 201);

		assertEquals(first, sandbox.nativeNorth("POST", "/v1/charges", body, id, 201));
		sandbox.nativeNorth("POST", "/v1/charges", Map.of("paymentId", UUID.randomUUID(), "amountMinor", 351,
				"currency", "USD", "token", "tok_card_wire"), id, 400);
		assertEquals(north + 1, sandbox.effects(true, CHARGE_EFFECTS));
	}

	@Test
	@Order(14)
	void shouldDetectProviderStatementDiscrepanciesWithoutChangingMoney() {
		var resolved = sandbox.api("GET", "/admin/reconciliation/statement/northpay", null, 200, ADMIN, null);
		assertTrue(resolved.toString().contains("RESOLVED"));
		assertTrue(resolved.toString().contains("UNMATCHED_REMOTE"));

		sandbox.control(true, "PUT", "/statement/DUPLICATE");
		assertTrue(sandbox.api("GET", "/admin/reconciliation/statement/northpay", null, 200, ADMIN, null).toString().contains("DUPLICATE"));

		sandbox.control(true, "PUT", "/statement/AMOUNT_MISMATCH");
		assertTrue(sandbox.api("GET", "/admin/reconciliation/statement/northpay", null, 200, ADMIN, null).toString().contains("MISMATCH"));
	}

	@Test
	@Order(15)
	void shouldReplayOutboxWithoutCreatingAnotherConsumerReceiptOrCharge() {
		long north = sandbox.effects(true, CHARGE_EFFECTS);
		UUID payment = captured(501);

		await().atMost(Duration.ofSeconds(25)).until(() -> count("""
				SELECT count(*) FROM consumed_events WHERE payload->>'aggregateId'=?
				""", payment.toString()) >= 3);

		int delivered = count("SELECT count(*) FROM consumed_events WHERE payload->>'aggregateId'=?", payment.toString());
		UUID event = jdbc().queryForObject("SELECT id FROM outbox_events WHERE aggregate_id=? LIMIT 1", UUID.class, payment);
		assertNotNull(event);
		var registry = sandbox.bean(MeterRegistry.class);
		var duplicate = registry.counter("payroute.kafka.audit", "disposition", "duplicate");
		double prior = duplicate.count();

		jdbc().update("UPDATE outbox_events SET published_at=NULL WHERE id=?", event);
		await().atMost(Duration.ofSeconds(15)).until(() -> count("SELECT count(*) FROM outbox_events WHERE id=? AND published_at IS NOT NULL", event) == 1);
		await().atMost(Duration.ofSeconds(15)).until(() -> duplicate.count() > prior);

		assertEquals(delivered, count("SELECT count(*) FROM consumed_events WHERE payload->>'aggregateId'=?", payment.toString()));
		assertEquals(north + 1, sandbox.effects(true, CHARGE_EFFECTS));
	}

	@Test
	@Tag("host-broker")
	@Order(16)
	void shouldCatchUpAfterKafkaBrokerStopsWithoutBlockingPayment() {
		assertNotNull(kafka, "Use Testcontainers mode for the broker fault test");
		var docker = DockerClientFactory.instance().client();
		docker.pauseContainerCmd(kafka.getContainerId()).exec();
		UUID payment;
		try {
			payment = captured(312);
			assertTrue(count("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND published_at IS NULL", payment) > 0);
		} finally {
			docker.unpauseContainerCmd(kafka.getContainerId()).exec();
		}

		await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
			assertEquals(0, count("SELECT count(*) FROM outbox_events WHERE aggregate_id=? AND published_at IS NULL", payment));
			assertEquals(3, count("SELECT count(*) FROM consumed_events WHERE payload->>'aggregateId'=?", payment.toString()));
		});
	}

	@Test
	@Order(17)
	void shouldRejectInvalidAmountsTokensAndMissingCredentials() {
		sandbox.api("GET", "/providers", null, 401, null, null);
		sandbox.api("GET", "/providers", null, 200, DEMO, null);
		sandbox.api("POST", "/payments", Map.of("amountMinor", "100", "currency", "USD", "paymentMethodToken", "tok_card_test",
				"merchantReference", "test"), 400, DEMO, key("strings"));
		sandbox.api("POST", "/payments", Map.of("amountMinor", 100, "currency", "USD", "paymentMethodToken", "invalid",
				"merchantReference", "test"), 400, DEMO, key("token"));
		sandbox.api("POST", "/payments", Map.of("amountMinor", 100, "currency", "USD", "paymentMethodToken", "tok_card_test",
				"merchantReference", "test"), 400, DEMO, null);
		sandbox.api("POST", "/payments", Map.of("amountMinor", 100, "currency", "JPY", "paymentMethodToken", "tok_card_test",
				"merchantReference", "test"), 422, DEMO, key("currency"));
	}

	@Test
	@Order(18)
	void shouldRequireManualEvidenceWhenProviderDoesNotOfferLookup() {
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.startGateway(true, false);
		try {
			sandbox.mode(true, "AFTER_DISCONNECT");
			UUID payment = id(sandbox.submit(key("no-lookup-capability"), 750, 202));
			sandbox.waitStatus(() -> sandbox.pay(payment), DISPUTED);
			UUID attempt = id(sandbox.attempt(payment, 0).path("attempt"));
			await().atMost(Duration.ofSeconds(15)).until(() ->
					count("SELECT count(*) FROM reconciliation_cases WHERE attempt_id=? AND details='LOOKUP_UNSUPPORTED'", attempt) == 1);
			assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
			assertEquals("APPLIED", sandbox.webhook(sandbox.event(attempt, key("confirmed-no-lookup")), null, 200)
					.path("disposition").asText());
			assertEquals(SUCCEEDED, sandbox.pay(payment).path("status").asText());
		} finally {
			sandbox.mode(true, "HEALTHY");
			sandbox.startGateway(true);
		}
	}

	@Test
	@Order(19)
	void shouldFailASealedChargeWhenThereIsNoEligibleAlternative() {
		long river = sandbox.effects(false, CHARGE_EFFECTS);
		sandbox.mode(true, "SAFE_UNAVAILABLE");

		String key = key("sealed-only-provider");
		var input = Map.of("amountMinor", 750, "currency", "EUR", "paymentMethodToken", "tok_card_test",
				"merchantReference", key);
		UUID payment = id(sandbox.api("POST", "/payments", input, 202, DEMO, key));
		sandbox.waitStatus(() -> sandbox.pay(payment), "FAILED");

		assertEquals(river, sandbox.effects(false, CHARGE_EFFECTS));
		assertEquals("NOT_PROCESSED", sandbox.attempt(payment, 0).path("attempt").path("state").asText());
	}

	@Test
	@Order(20)
	void shouldRejectMismatchedRefundReferenceAndUseTheOriginalCapture() {
		UUID payment = captured(850);
		long north = sandbox.effects(true, REFUND_EFFECTS);
		sandbox.mode(true, "AFTER_DISCONNECT");

		UUID refund = id(sandbox.refund(payment, key("refund-webhook"), 400, 202));
		sandbox.waitStatus(() -> sandbox.refund(refund), DISPUTED);

		UUID attempt = jdbc().queryForObject("SELECT a.id FROM attempts a JOIN jobs j ON j.id=a.job_id WHERE j.refund_id=?",
				UUID.class, refund);
		String eventId = key("refund-correct");
		JsonNode event = sandbox.event(attempt, eventId);
		String wrongRef = event.path("body").asText()
				.replace(sandbox.pay(payment).path("providerReference").asText(), "different_capture")
				.replace(eventId, key("refund-wrong-reference"));

		assertEquals("MISMATCH", sandbox.webhookRaw(wrongRef, event.path("timestamp").asText(), 200).path("disposition").asText());
		assertEquals(400, sandbox.pay(payment).path("reservedMinor").asLong());
		assertEquals(DISPUTED, sandbox.refund(refund).path("status").asText());
		assertEquals("APPLIED", sandbox.webhook(event, null, 200).path("disposition").asText());
		assertEquals(SUCCEEDED, sandbox.refund(refund).path("status").asText());
		assertEquals(north + 1, sandbox.effects(true, REFUND_EFFECTS));
		assertEquals(0, sandbox.pay(payment).path("reservedMinor").asLong());
	}

	private static String key(String suffix) {
		return suffix + "-" + UUID.randomUUID();
	}

	private static UUID captured(long amount) {
		UUID payment = id(sandbox.submit(key("capture"), amount, 202));
		sandbox.waitStatus(() -> sandbox.pay(payment), SUCCEEDED);
		return payment;
	}

	private static Work prepare() {
		return sandbox.bean(WorkTransactions.class).prepare().orElseThrow();
	}

	private static void expireLease(UUID jobId) {
		assertEquals(1, jdbc().update("UPDATE jobs SET lease_until=clock_timestamp()-interval '1 second' WHERE id=?", jobId));
	}

	private static JdbcTemplate jdbc() {
		return sandbox.bean(JdbcTemplate.class);
	}

	private static int count(String query, Object... args) {
		return jdbc().queryForObject(query, Integer.class, args);
	}

	private static <T> List<T> concurrent(int callers, Callable<T> request) throws Exception {
		var waiting = new CountDownLatch(callers);
		var start = new CountDownLatch(1);
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			var pending = new ArrayList<java.util.concurrent.Future<T>>();
			for (int index = 0; index < callers; index++) {
				pending.add(pool.submit(() -> {
					waiting.countDown();
					assertTrue(start.await(10, TimeUnit.SECONDS));
					return request.call();
				}));
			}
			assertTrue(waiting.await(10, TimeUnit.SECONDS));
			start.countDown();
			var results = new ArrayList<T>();
			for (var next : pending) {
				results.add(next.get(20, TimeUnit.SECONDS));
			}
			return results;
		}
	}

	private static String required(String key) {
		return java.util.Objects.requireNonNull(System.getenv(key), key);
	}
}
