package dev.payroute.domain;

/** Stable identifier for a configured sandbox provider */
public enum ProviderId {
	NORTHPAY("northpay"), RIVERPAY("riverpay");

	private final String value;

	ProviderId(String value) {
		this.value = value;
	}

	/**
	 * Returns the auditable provider identifier
	 *
	 * @return lowercase identifier
	 */
	public String value() {
		return value;
	}

	@Override
	public String toString() {
		return value;
	}

	/**
	 * Resolves a lowercase provider identifier
	 *
	 * @param value external identifier
	 * @return the matching provider
	 * @throws IllegalArgumentException for unknown providers
	 */
	public static ProviderId parse(String value) {
		return switch (value) {
			case "northpay" -> NORTHPAY;
			case "riverpay" -> RIVERPAY;
			case null, default -> throw new IllegalArgumentException("Unknown provider");
		};
	}
}
