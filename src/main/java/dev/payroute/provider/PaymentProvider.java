package dev.payroute.provider;

import java.util.List;
import java.util.UUID;

import dev.payroute.domain.Money;
import dev.payroute.domain.ProviderId;

/** A provider adapter with explicit remote idempotency and evidence semantics */
public interface PaymentProvider {
	/** Type of remote money movement */
	enum Operation { CHARGE, REFUND }

	/** Normalized transport or provider outcome */
	enum Outcome {
		SUCCESS, DECLINED, NOT_PROCESSED, ABSENT, PENDING, UNKNOWN, DEFERRED;

		/**
		 * Tests whether the provider has given a terminal remote outcome
		 *
		 * @return whether evidence can settle an attempt
		 */
		public boolean terminal() {
			return this == SUCCESS || this == DECLINED || this == NOT_PROCESSED;
		}
	}

	/** Indicates which recovery mechanisms the provider guarantees */
	record Capabilities(boolean idempotentWrites, boolean lookup) {}

	/** A locally persisted command. Its request ID stays stable across retries */
	record Command(UUID requestId, UUID paymentId, UUID refundId, Money money, String methodToken, String captureReference) {
		/**
		 * Derives the operation from the presence of a refund ID
		 *
		 * @return charge or refund
		 */
		public Operation operation() {
			return refundId == null ? Operation.CHARGE : Operation.REFUND;
		}
	}

	/**
	 * Normalized evidence. ABSENT is a lookup observation and permits only same-key replay.
	 * NOT_PROCESSED represents a durable provider seal against executing that key later
	 */
	record Evidence(Outcome outcome, Operation operation, UUID requestId, Money money,
			String reference, String captureReference, String reason) {
		/**
		 * Records an outcome which cannot establish whether money moved
		 *
		 * @param reason redacted classification code
		 * @return unresolved evidence
		 */
		public static Evidence unknown(String reason) {
			return new Evidence(Outcome.UNKNOWN, null, null, null, null, null, reason);
		}

		/**
		 * Records that the local transport guard deferred the call before any provider I/O
		 *
		 * @param reason redacted guard code
		 * @return deferred evidence
		 */
		public static Evidence deferred(String reason) {
			return new Evidence(Outcome.DEFERRED, null, null, null, null, null, reason);
		}
	}

	/** Authenticated provider event and its normalized evidence */
	record Webhook(String eventId, Evidence evidence) {}

	/**
	 * Returns the configured provider identifier
	 *
	 * @return stable ID
	 */
	ProviderId id();

	/**
	 * Returns the remote guarantees used during recovery
	 *
	 * @return provider capabilities
	 */
	Capabilities capabilities();

	/**
	 * Performs a single charge or refund using the persisted request ID
	 *
	 * @param command durable provider command
	 * @return normalized evidence
	 */
	Evidence submit(Command command);

	/**
	 * Queries one persisted operation key without initiating movement
	 *
	 * @param command durable provider command
	 * @return normalized evidence
	 */
	Evidence lookup(Command command);

	/**
	 * Returns the synthetic operation ledger, including settled refunds
	 *
	 * @return immutable snapshot of provider entries
	 */
	List<Evidence> statement();

	/**
	 * Authenticates and parses a webhook at the provider boundary
	 *
	 * @param timestamp epoch seconds as sent on the wire
	 * @param signature lowercase HMAC in hexadecimal
	 * @param body exact request bytes
	 * @return authenticated event
	 * @throws IllegalArgumentException if authentication or payload validation fails
	 */
	Webhook webhook(String timestamp, String signature, byte[] body);
}
