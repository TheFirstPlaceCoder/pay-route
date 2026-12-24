package dev.payroute.domain;

/** Payment and refund transition rules independent of storage and transport */
public final class Lifecycle {
	/** Lifecycle of an automatically captured payment */
	public enum Payment {
		CREATED, PROCESSING, UNKNOWN, SUCCEEDED, DECLINED, FAILED
	}

	/** Lifecycle of a refund against an existing capture */
	public enum Refund {
		PENDING, PROCESSING, UNKNOWN, SUCCEEDED, FAILED
	}

	/** Recorded state of one provider request */
	public enum Attempt {
		READY, SENT, UNKNOWN, SUCCEEDED, DECLINED, NOT_PROCESSED, FAILED;

		/**
		 * Reports whether provider evidence can still change the attempt
		 *
		 * @return whether the provider outcome remains unsettled
		 */
		public boolean unsettled() {
			return this == READY || this == SENT || this == UNKNOWN;
		}
	}

	private Lifecycle() {}

	/**
	 * Tests a payment transition. UNKNOWN to PROCESSING requires a sealed prior attempt
	 *
	 * @param from current status
	 * @param to proposed status
	 * @return whether the transition is structurally allowed
	 */
	public static boolean allows(Payment from, Payment to) {
		return switch (from) {
			case CREATED -> to == Payment.PROCESSING;
			case PROCESSING -> to == Payment.UNKNOWN || to == Payment.SUCCEEDED || to == Payment.DECLINED || to == Payment.FAILED;
			case UNKNOWN -> to == Payment.PROCESSING || to == Payment.SUCCEEDED || to == Payment.DECLINED || to == Payment.FAILED;
			case SUCCEEDED, DECLINED, FAILED -> false;
		};
	}

	/**
	 * Tests a refund transition. Only confirmed failure may release its reservation
	 *
	 * @param from current status
	 * @param to proposed status
	 * @return whether the transition is structurally allowed
	 */
	public static boolean allows(Refund from, Refund to) {
		return switch (from) {
			case PENDING -> to == Refund.PROCESSING;
			case PROCESSING -> to == Refund.UNKNOWN || to == Refund.SUCCEEDED || to == Refund.FAILED;
			case UNKNOWN -> to == Refund.SUCCEEDED || to == Refund.FAILED;
			case SUCCEEDED, FAILED -> false;
		};
	}

	/**
	 * Checks whether a refund can be reserved against the remaining capture
	 *
	 * @param captured captured amount
	 * @param refunded amount already refunded
	 * @param reserved amount held for unsettled refunds
	 * @param requested proposed refund amount
	 * @return whether the reservation fits
	 */
	public static boolean canReserve(long captured, long refunded, long reserved, long requested) {
		return requested > 0 && requested <= captured - refunded - reserved;
	}
}
