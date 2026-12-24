package dev.payroute.application;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.payroute.domain.Money;
import dev.payroute.domain.ProviderId;
import dev.payroute.provider.PaymentProvider;
import dev.payroute.provider.PaymentProvider.Command;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Outcome;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProviderRegistryTest {
	private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

	@AfterEach
	void closeRegistry() {
		metrics.close();
	}

	@Test
	void shouldKeepLookupCircuitAvailableForValidPendingEvidence() {
		var adapter = new Probe(Outcome.PENDING);
		var registry = new ProviderRegistry(List.of(adapter), metrics);

		var command = command(null);
		for (int index = 0; index < 12; index++) {
			assertEquals(Outcome.PENDING, registry.lookup(adapter.id(), command).outcome());
		}

		assertEquals(12, adapter.calls.get());
	}

	@Test
	void shouldDeferLocallyWhenChargeCircuitOpensAndLeaveRefundCircuitAvailable() {
		var adapter = new Probe(Outcome.UNKNOWN);
		var registry = new ProviderRegistry(List.of(adapter), metrics);
		var command = command(null);

		for (int index = 0; index < 6; index++) {
			assertEquals(Outcome.UNKNOWN, registry.submit(adapter.id(), command).outcome());
		}

		var guarded = registry.submit(adapter.id(), command);
		assertEquals(Outcome.DEFERRED, guarded.outcome());
		assertEquals("CIRCUIT_OPEN", guarded.reason());
		assertEquals(6, adapter.calls.get());
		assertEquals(Outcome.UNKNOWN, registry.submit(adapter.id(), command(UUID.randomUUID())).outcome());
		assertEquals(7, adapter.calls.get());
	}

	@Test
	void shouldKeepChargeCircuitAvailableAfterBusinessDeclines() {
		var adapter = new Probe(Outcome.DECLINED);
		var registry = new ProviderRegistry(List.of(adapter), metrics);

		var command = command(null);
		for (int index = 0; index < 12; index++) {
			assertEquals(Outcome.DECLINED, registry.submit(adapter.id(), command).outcome());
		}

		assertEquals(12, adapter.calls.get());
	}

	private static Command command(UUID refund) {
		return new Command(UUID.randomUUID(), UUID.randomUUID(), refund, new Money(123, "USD"), "tok_card_probe", null);
	}

	private static final class Probe implements PaymentProvider {
		private final AtomicInteger calls = new AtomicInteger();
		private final Outcome result;

		private Probe(Outcome result) {
			this.result = result;
		}

		@Override
		public ProviderId id() {
			return ProviderId.NORTHPAY;
		}

		@Override
		public Capabilities capabilities() {
			return new Capabilities(true, true);
		}

		@Override
		public Evidence submit(Command command) {
			calls.incrementAndGet();
			return new Evidence(result, command.operation(), command.requestId(), command.money(), null, null, "test outcome");
		}

		@Override
		public Evidence lookup(Command command) {
			return submit(command);
		}

		@Override
		public List<Evidence> statement() {
			return List.of();
		}

		@Override
		public Webhook webhook(String timestamp, String signature, byte[] body) {
			throw new UnsupportedOperationException();
		}
	}
}
