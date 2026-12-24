package dev.payroute.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import dev.payroute.domain.Lifecycle.Attempt;
import dev.payroute.domain.Lifecycle.Payment;
import dev.payroute.domain.Lifecycle.Refund;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LifecycleTest {
	@ParameterizedTest
	@MethodSource("paymentPairs")
	void shouldRestrictPaymentTransitions(Payment from, Payment to, boolean allowed) {
		assertEquals(allowed, Lifecycle.allows(from, to));
	}

	@ParameterizedTest
	@MethodSource("refundPairs")
	void shouldRestrictRefundTransitions(Refund from, Refund to, boolean allowed) {
		assertEquals(allowed, Lifecycle.allows(from, to));
	}

	@ParameterizedTest
	@CsvSource({"READY,true", "SENT,true", "UNKNOWN,true", "SUCCEEDED,false", "DECLINED,false", "NOT_PROCESSED,false", "FAILED,false"})
	void shouldDistinguishUnsettledAttempts(Attempt attempt, boolean unsettled) {
		assertEquals(unsettled, attempt.unsettled());
	}

	@ParameterizedTest
	@CsvSource({"100,30,20,50,true", "100,30,20,51,false", "100,100,0,1,false",
			"100,0,100,1,false", "100,0,0,0,false", "100,0,0,-1,false", "1000000000,0,0,1000000000,true"})
	void shouldCountUnknownReservationsAgainstTheCapture(long captured, long refunded, long reserved, long requested, boolean allowed) {
		assertEquals(allowed, Lifecycle.canReserve(captured, refunded, reserved, requested));
	}

	static Stream<Arguments> paymentPairs() {
		Map<Payment, EnumSet<Payment>> allowed = Map.of(Payment.CREATED, EnumSet.of(Payment.PROCESSING),
				Payment.PROCESSING, EnumSet.of(Payment.UNKNOWN, Payment.SUCCEEDED, Payment.DECLINED, Payment.FAILED),
				Payment.UNKNOWN, EnumSet.of(Payment.PROCESSING, Payment.SUCCEEDED, Payment.DECLINED, Payment.FAILED));
		return Stream.of(Payment.values()).flatMap(from -> Stream.of(Payment.values()).map(to ->
				Arguments.of(from, to, allowed.getOrDefault(from, EnumSet.noneOf(Payment.class)).contains(to))));
	}

	static Stream<Arguments> refundPairs() {
		Map<Refund, EnumSet<Refund>> allowed = Map.of(Refund.PENDING, EnumSet.of(Refund.PROCESSING),
				Refund.PROCESSING, EnumSet.of(Refund.UNKNOWN, Refund.SUCCEEDED, Refund.FAILED),
				Refund.UNKNOWN, EnumSet.of(Refund.SUCCEEDED, Refund.FAILED));
		return Stream.of(Refund.values()).flatMap(from -> Stream.of(Refund.values()).map(to ->
				Arguments.of(from, to, allowed.getOrDefault(from, EnumSet.noneOf(Refund.class)).contains(to))));
	}
}
