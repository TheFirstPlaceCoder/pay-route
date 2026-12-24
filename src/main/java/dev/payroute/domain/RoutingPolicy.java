package dev.payroute.domain;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable provider capability and fee snapshot
 *
 * @param version monotonically increasing policy version
 * @param strategy ordering strategy
 * @param rules one rule per participating provider
 */
public record RoutingPolicy(long version, Strategy strategy, List<Rule> rules) {
	/** Deterministic ordering choices */
	public enum Strategy {
		PRIORITY(Comparator.comparingInt(Candidate::priority).thenComparingLong(Candidate::feeMinor)),
		COST(Comparator.comparingLong(Candidate::feeMinor).thenComparingInt(Candidate::priority));

		private final Comparator<Candidate> order;

		Strategy(Comparator<Candidate> order) {
			this.order = Comparator.comparing(Candidate::degraded).thenComparing(order)
					.thenComparing(candidate -> candidate.provider().value());
		}
	}

	/** Configured acceptance limits and fee schedule for a provider */
	public record Rule(ProviderId provider, boolean enabled, Set<String> currencies, Set<String> methods,
			long minAmount, long maxAmount, int priority, int basisPoints, long fixedMinor) {
		/**
		 * Validates limits, supported methods and fee bounds
		 *
		 * @throws IllegalArgumentException if capabilities or fee bounds are invalid
		 */
		public Rule {
			if (provider == null || currencies == null || methods == null) {
				throw new IllegalArgumentException("Provider and capabilities are required");
			}
			if (currencies.stream().anyMatch(Objects::isNull) || methods.stream().anyMatch(Objects::isNull)) {
				throw new IllegalArgumentException("Provider capability cannot be null");
			}

			currencies = Set.copyOf(currencies);
			methods = Set.copyOf(methods);

			if (currencies.isEmpty() || methods.isEmpty() || !Set.of("card", "wallet").containsAll(methods)
					|| minAmount < 1 || maxAmount < minAmount || maxAmount > Money.MAX_AMOUNT
					|| priority < 0 || basisPoints < 0 || basisPoints > 10_000
					|| fixedMinor < 0 || fixedMinor > Money.MAX_AMOUNT) {
				throw new IllegalArgumentException("Invalid provider rule");
			}
			for (String currency : currencies) {
				new Money(1, currency);
			}
		}

		/**
		 * Prices a charge, rounding any fractional minor unit up before adding the fixed fee
		 *
		 * @param money bounded sandbox charge amount
		 * @return fee in the input currency's minor unit
		 */
		public long fee(Money money) {
			return (money.amountMinor() * basisPoints + 9_999) / 10_000 + fixedMinor;
		}
	}

	/** Observed charge transport health for the local instance */
	public record Health(boolean degraded, int inFlight, long samples, long successful) {
		/** Initial observation when no metrics have been collected */
		public static final Health EMPTY = new Health(false, 0, 0, 0);
	}

	/** Redacted provider score saved in the routing audit */
	public record Candidate(ProviderId provider, int priority, long feeMinor, boolean degraded,
			int inFlight, long samples, long successful, String reason) {}

	/**
	 * Validates the immutable policy snapshot and rejects duplicate provider rules
	 *
	 * @throws IllegalArgumentException if the policy version or list of rules is invalid
	 */
	public RoutingPolicy {
		Objects.requireNonNull(strategy);
		rules = List.copyOf(rules);
		if (version < 1 || rules.isEmpty()) {
			throw new IllegalArgumentException("Invalid routing policy");
		}

		var providers = new HashSet<ProviderId>();
		for (Rule rule : rules) {
			if (!providers.add(rule.provider())) {
				throw new IllegalArgumentException("Duplicate provider");
			}
		}
	}

	/**
	 * Filters ineligible providers and orders the remaining candidates from one policy snapshot
	 *
	 * @param money charge amount
	 * @param method synthetic method type
	 * @param health locally observed provider health
	 * @return immutable ranking
	 */
	public List<Candidate> rank(Money money, String method, Map<ProviderId, Health> health) {
		return rules.stream()
				.filter(rule -> rule.enabled() && rule.currencies().contains(money.currency()) && rule.methods().contains(method)
						&& money.amountMinor() >= rule.minAmount() && money.amountMinor() <= rule.maxAmount())
				.map(rule -> {
					Health current = health.getOrDefault(rule.provider(), Health.EMPTY);
					return new Candidate(rule.provider(), rule.priority(), rule.fee(money), current.degraded(), current.inFlight(),
							current.samples(), current.successful(), current.degraded() ? "DEGRADED" : "ELIGIBLE");
				})
				.sorted(strategy.order)
				.toList();
	}
}
