package dev.payroute.application;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;

import dev.payroute.domain.ProviderId;
import dev.payroute.domain.RoutingPolicy.Health;
import dev.payroute.provider.PaymentProvider;
import dev.payroute.provider.PaymentProvider.Command;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Outcome;

/** Executes provider calls with operation-specific circuit breakers and bounded bulkheads */
public final class ProviderRegistry {
	private enum Action { CHARGE, REFUND, CHARGE_LOOKUP, REFUND_LOOKUP }

	private final Map<ProviderId, Channel> channels;
	private final MeterRegistry metrics;

	ProviderRegistry(List<PaymentProvider> providers, MeterRegistry metrics) {
		var configured = new EnumMap<ProviderId, Channel>(ProviderId.class);
		for (var provider : providers) {
			configured.put(provider.id(), new Channel(provider));
		}
		this.channels = Map.copyOf(configured);
		this.metrics = metrics;
	}

	/** Reads capabilities, verifies webhooks or retrieves statements outside money movement */
	public PaymentProvider adapter(ProviderId id) {
		return channels.get(id).provider;
	}

	/** Returns observed charge health for routing and provider inspection */
	public Map<ProviderId, Health> health() {
		var snapshot = new EnumMap<ProviderId, Health>(ProviderId.class);
		channels.forEach((id, channel) -> {
			Guard guard = channel.guards.get(Action.CHARGE);
			var state = guard.breaker.getState();
			snapshot.put(id, new Health(state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN,
					guard.inFlight.get(), guard.samples.sum(), guard.successful.sum()));
		});

		return Map.copyOf(snapshot);
	}

	/** Sends the persisted provider command once */
	public Evidence submit(ProviderId id, Command command) {
		return execute(id, Action.valueOf(command.operation().name()), () -> adapter(id).submit(command));
	}

	/** Looks up the existing provider command key */
	public Evidence lookup(ProviderId id, Command command) {
		return execute(id, Action.valueOf(command.operation().name() + "_LOOKUP"), () -> adapter(id).lookup(command));
	}

	private Evidence execute(ProviderId id, Action action, Supplier<Evidence> request) {
		Guard guard = channels.get(id).guards.get(action);
		Evidence result;

		try {
			result = guard.bulkhead.executeSupplier(() -> guard.breaker.executeSupplier(() -> {
				guard.inFlight.incrementAndGet();
				try {
					Evidence sample = request.get();
					guard.samples.increment();
					if (sample.outcome() == Outcome.SUCCESS) {
						guard.successful.increment();
					}
					return sample;
				} finally {
					guard.inFlight.decrementAndGet();
				}
			}));
		} catch (CallNotPermittedException ex) {
			result = Evidence.deferred("CIRCUIT_OPEN");
		} catch (BulkheadFullException ex) {
			result = Evidence.deferred("BULKHEAD_FULL");
		}
		metrics.counter("payroute.provider.results", "provider", id.value(), "operation", action.name(),
				"outcome", result.outcome().name()).increment();

		return result;
	}

	private static final class Channel {
		private final PaymentProvider provider;
		private final Map<Action, Guard> guards = new EnumMap<>(Action.class);

		private Channel(PaymentProvider provider) {
			this.provider = provider;
			for (Action action : Action.values()) {
				guards.put(action, new Guard(provider.id().value() + "-" + action.name()));
			}
		}
	}

	private static final class Guard {
		private final CircuitBreaker breaker;
		private final Bulkhead bulkhead;
		private final AtomicInteger inFlight = new AtomicInteger();
		private final LongAdder samples = new LongAdder();
		private final LongAdder successful = new LongAdder();

		private Guard(String name) {
			breaker = CircuitBreaker.of(name, CircuitBreakerConfig.custom()
					.slidingWindowSize(12).minimumNumberOfCalls(6).failureRateThreshold(60)
					.waitDurationInOpenState(Duration.ofSeconds(4)).permittedNumberOfCallsInHalfOpenState(2)
					.recordResult(result -> result instanceof Evidence evidence && evidence.outcome() == Outcome.UNKNOWN)
					.build());
			bulkhead = Bulkhead.of(name, BulkheadConfig.custom().maxConcurrentCalls(4).build());
		}
	}
}
