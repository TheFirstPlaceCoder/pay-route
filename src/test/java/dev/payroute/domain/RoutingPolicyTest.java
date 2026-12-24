package dev.payroute.domain;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.payroute.domain.RoutingPolicy.Candidate;
import dev.payroute.domain.RoutingPolicy.Health;
import dev.payroute.domain.RoutingPolicy.Rule;
import dev.payroute.domain.RoutingPolicy.Strategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoutingPolicyTest {
	@ParameterizedTest
	@CsvSource({"0,USD", "-1,USD", "1000000001,USD", "10,usd", "10,ZZZ", "10,XXX", "10,", "10,US"})
	void shouldRejectInvalidMoney(long amount, String currency) {
		assertThrows(IllegalArgumentException.class, () -> new Money(amount, currency));
	}

	@ParameterizedTest
	@CsvSource({"1,0,0,0", "1,1,4,5", "10,1000,1,2", "11,1000,1,3", "1000000000,10000,1000000000,2000000000"})
	void shouldRoundOnlyFractionalMinorFeesUp(long amount, int basisPoints, long fixed, long fee) {
		var rule = rule(ProviderId.NORTHPAY, true, 1, Money.MAX_AMOUNT, 10, basisPoints, fixed);

		assertEquals(fee, rule.fee(new Money(amount, "USD")));
	}

	@ParameterizedTest
	@CsvSource({"PRIORITY,northpay", "COST,riverpay"})
	void shouldRankBySelectedStrategy(Strategy strategy, String first) {
		var policy = new RoutingPolicy(1, strategy, List.of(rule(ProviderId.RIVERPAY, true, 1, 10000, 2, 10, 0),
				rule(ProviderId.NORTHPAY, true, 1, 10000, 1, 40, 5)));

		assertEquals(ProviderId.parse(first), policy.rank(new Money(10000, "USD"), "card", Map.of()).getFirst().provider());
	}

	@Test
	void shouldPrioritizeHealthyProvidersAndBreakTiesByStableId() {
		var policy = new RoutingPolicy(1, Strategy.PRIORITY, List.of(rule(ProviderId.RIVERPAY, true, 1, 20, 1, 0, 0),
				rule(ProviderId.NORTHPAY, true, 1, 20, 1, 0, 0)));
		var money = new Money(20, "USD");

		assertEquals(List.of(ProviderId.NORTHPAY, ProviderId.RIVERPAY),
				policy.rank(money, "card", Map.of()).stream().map(Candidate::provider).toList());
		var degraded = new Health(true, 4, 10, 6);
		var ranking = policy.rank(money, "card", Map.of(ProviderId.NORTHPAY, degraded));

		assertEquals(ProviderId.RIVERPAY, ranking.getFirst().provider());
		assertEquals(new Candidate(ProviderId.NORTHPAY, 1, 0, true, 4, 10, 6, "DEGRADED"), ranking.getLast());
	}

	@ParameterizedTest
	@CsvSource({"1,USD,card,0", "2,USD,card,1", "20,USD,card,1", "21,USD,card,0", "10,EUR,card,0", "10,USD,wallet,0"})
	void shouldFilterDisabledUnsupportedAndOutOfRangeProviders(long amount, String currency, String method, int count) {
		var policy = new RoutingPolicy(1, Strategy.PRIORITY, List.of(rule(ProviderId.NORTHPAY, false, 1, 30, 1, 0, 0),
				rule(ProviderId.RIVERPAY, true, 2, 20, 1, 0, 0)));

		assertEquals(count, policy.rank(new Money(amount, currency), method, Map.of()).size());
	}

	@ParameterizedTest
	@CsvSource({"0,2,0,0,0", "5,2,0,0,0", "1,1000000001,0,0,0", "1,2,-1,0,0",
			"1,2,0,-1,0", "1,2,0,10001,0", "1,2,0,0,-1", "1,2,0,0,1000000001"})
	void shouldRejectInvalidNumericRules(long min, long max, int priority, int bps, long fixed) {
		assertThrows(IllegalArgumentException.class, () -> rule(ProviderId.NORTHPAY, true, min, max, priority, bps, fixed));
	}

	@Test
	void shouldRejectInvalidSnapshotsAndCapabilities() {
		var valid = rule(ProviderId.NORTHPAY, true, 1, 20, 1, 0, 0);

		assertThrows(IllegalArgumentException.class, () -> new RoutingPolicy(0, Strategy.COST, List.of(valid)));
		assertThrows(IllegalArgumentException.class, () -> new RoutingPolicy(1, Strategy.COST, List.of()));
		assertThrows(IllegalArgumentException.class, () -> new RoutingPolicy(1, Strategy.COST, List.of(valid, valid)));
		assertThrows(IllegalArgumentException.class, () -> new Rule(null, true, Set.of("USD"), Set.of("card"), 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, null, Set.of("card"), 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, Set.of("USD"), null, 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, Set.of(), Set.of("card"), 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, Set.of("USD"), Set.of(), 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, Set.of("USD"), Set.of("cash"), 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, Set.of("XYZ"), Set.of("card"), 1, 2, 1, 0, 0));
		var currencies = new java.util.HashSet<>(Set.of("USD"));
		var copied = new Rule(valid.provider(), true, currencies, Set.of("card"), 1, 2, 1, 0, 0);
		currencies.clear();
		assertTrue(copied.currencies().contains("USD"));
		currencies.add(null);

		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, currencies, Set.of("card"), 1, 2, 1, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new Rule(valid.provider(), true, Set.of("USD"),
				new java.util.HashSet<>(Arrays.asList("card", null)), 1, 2, 1, 0, 0));
	}

	@ParameterizedTest
	@ValueSource(strings = {"NorthPay", "other"})
	@NullSource
	void shouldRejectUnknownProviderIds(String value) {
		assertThrows(IllegalArgumentException.class, () -> ProviderId.parse(value));
	}

	private static Rule rule(ProviderId id, boolean enabled, long min, long max, int priority, int bps, long fixed) {
		return new Rule(id, enabled, Set.of("USD"), Set.of("card"), min, max, priority, bps, fixed);
	}
}
