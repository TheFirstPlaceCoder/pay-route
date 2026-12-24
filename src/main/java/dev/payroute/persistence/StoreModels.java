package dev.payroute.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.payroute.domain.Lifecycle;
import dev.payroute.domain.Money;
import dev.payroute.domain.ProviderId;
import dev.payroute.domain.RoutingPolicy;
import dev.payroute.provider.PaymentProvider.Command;

/** Immutable records exchanged between transactional services and the JDBC store */
public final class StoreModels {
	private StoreModels() {}

	/** Primary payment, including the locally managed refund balance */
	public record PaymentIntent(UUID id, String merchant, Money money, String methodToken, String merchantReference,
			Lifecycle.Payment status, ProviderId provider, String providerReference, long capturedMinor,
			long refundedMinor, long reservedMinor, Instant createdAt, Instant updatedAt) {}

	/** Refund and its fixed provider assignment */
	public record Refund(UUID id, UUID paymentId, String merchant, Money money, ProviderId provider,
			String providerReference, Lifecycle.Refund status, Instant createdAt, Instant updatedAt) {}

	/** Provider attempt, with an ID that doubles as the remote idempotency key */
	public record PaymentAttempt(UUID id, UUID jobId, ProviderId provider, int ordinal, Lifecycle.Attempt state,
			String reason, int checks, String providerReference, Instant createdAt, Instant updatedAt) {}

	/** Durable routing audit for an attempt */
	public record RoutingDecision(long policyVersion, UUID correlationId, ProviderId chosenProvider,
			List<RoutingPolicy.Candidate> ranking, String reason) {}

	/** Redacted attempt and routing audit */
	public record AttemptView(PaymentAttempt attempt, RoutingDecision routing) {}

	/** Claimed job; only the matching active fence may commit worker results */
	public record Job(UUID id, UUID paymentId, UUID refundId, long fence, boolean paused, boolean done) {}

	/** A prepared, committed request and the action to take outside its database transaction */
	public record Work(Job job, PaymentAttempt attempt, Command command, boolean firstSend) {}

	/** Merchant operation key and its canonical payload fingerprint */
	public record Idempotency(String digest, UUID resourceId) {}

	/** Retained provider evidence problem for administrative inspection */
	public record ReconciliationCase(UUID attemptId, String reason, String details, Instant openedAt, Instant resolvedAt) {}

	/** Durable at-least-once event and its current publisher fence */
	public record OutboxEvent(UUID id, UUID aggregateId, String eventType, String payload, long fence) {}
}
