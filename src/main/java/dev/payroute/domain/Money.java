package dev.payroute.domain;

import java.util.Currency;

/**
 * An exact, positive amount in ISO 4217 minor units
 *
 * @param amountMinor amount in the minor unit of the currency
 * @param currency uppercase ISO 4217 code with defined minor units
 */
public record Money(long amountMinor, String currency) {
	/** Largest amount accepted by the sandbox */
	public static final long MAX_AMOUNT = 1_000_000_000L;

	/**
	 * Validates the sandbox amount and currency
	 *
	 * @throws IllegalArgumentException if either value is outside the sandbox contract
	 */
	public Money {
		if (amountMinor < 1 || amountMinor > MAX_AMOUNT) {
			throw new IllegalArgumentException("Amount is outside the supported range");
		}

		if (currency == null || !currency.matches("[A-Z]{3}") || Currency.getInstance(currency).getDefaultFractionDigits() < 0) {
			throw new IllegalArgumentException("Currency must be an ISO 4217 code with minor units");
		}
	}
}
