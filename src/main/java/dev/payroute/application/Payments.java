package dev.payroute.application;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.payroute.domain.Lifecycle;
import dev.payroute.domain.Money;
import dev.payroute.domain.RoutingPolicy;
import dev.payroute.persistence.EventStore;
import dev.payroute.persistence.Ledger;
import dev.payroute.persistence.RouteBook;
import dev.payroute.persistence.StoreModels.AttemptView;
import dev.payroute.persistence.StoreModels.PaymentIntent;
import dev.payroute.persistence.StoreModels.Refund;
import dev.payroute.persistence.StoreModels.RoutingDecision;
import dev.payroute.provider.PaymentProvider.Operation;
import dev.payroute.provider.Signatures;

/** Merchant-scoped command acceptance and query operations */
@Service
@Profile("!simulator")
public class Payments {
	private final Ledger ledger;
	private final RouteBook routes;
	private final EventStore events;
	private final ProviderRegistry providers;
	private final MeterRegistry metrics;

	Payments(Ledger ledger, RouteBook routes, EventStore events, ProviderRegistry providers, MeterRegistry metrics) {
		this.ledger = ledger;
		this.routes = routes;
		this.events = events;
		this.providers = providers;
		this.metrics = metrics;
	}

	/** Creates a payment and its first durable provider attempt, or returns the existing resource */
	@Transactional
	public PaymentIntent create(String merchant, String key, long amountMinor, String currency, String token, String reference) {
		Money money = new Money(amountMinor, currency);
		if (token == null || !token.matches("tok_(card|wallet)_[A-Za-z0-9_-]{1,56}")) {
			throw new IllegalArgumentException("Invalid synthetic payment method token");
		}
		if (reference == null || !reference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}")) {
			throw new IllegalArgumentException("Invalid merchant reference");
		}

		UUID id = UUID.randomUUID();
		UUID owned = deduplicate(merchant, Operation.CHARGE, key, id, Long.toString(amountMinor), currency, token, reference);
		if (!id.equals(owned)) {
			return payment(merchant, owned);
		}

		var timer = Timer.start(metrics);
		RoutingPolicy policy = routes.current();
		var ranking = policy.rank(money, token.split("_", 3)[1], providers.health());
		timer.stop(metrics.timer("payroute.routing.duration", "strategy", policy.strategy().name()));

		if (ranking.isEmpty()) {
			throw new Rejected(Rejected.Kind.NOT_ELIGIBLE, "No provider can accept this payment");
		}

		var provider = ranking.getFirst().provider();
		ledger.insertPayment(id, merchant, money, token, reference, provider);
		UUID job = ledger.insertJob(id, null);
		var attempt = ledger.insertAttempt(job, provider, 1);

		routes.record(attempt, new RoutingDecision(policy.version(), id, provider, ranking, "INITIAL_RANK"));
		events.append(id, id, attempt.id(), "payment.created", Lifecycle.Payment.CREATED.name());

		return ledger.payment(id);
	}

	/** Reserves a full or partial refund against the source payment */
	@Transactional
	public Refund createRefund(String merchant, UUID paymentId, String key, long amountMinor) {
		if (amountMinor < 1 || amountMinor > Money.MAX_AMOUNT) {
			throw new IllegalArgumentException("Refund amount is outside the supported range");
		}

		UUID id = UUID.randomUUID();
		UUID owned = deduplicate(merchant, Operation.REFUND, key, id, paymentId.toString(), Long.toString(amountMinor));
		if (!id.equals(owned)) {
			return refund(merchant, owned);
		}

		// Блокировка платежа сохраняет резерв возвратов при конкурирующих запросах с разными ключами
		var payment = ledger.scopedPayment(paymentId, merchant, true).orElseThrow(Payments::missing);
		if (payment.status() != Lifecycle.Payment.SUCCEEDED
				|| !Lifecycle.canReserve(payment.capturedMinor(), payment.refundedMinor(), payment.reservedMinor(), amountMinor)) {
			throw new Rejected(Rejected.Kind.CONFLICT, "Refund exceeds the available captured balance");
		}

		Money money = new Money(amountMinor, payment.money().currency());
		ledger.insertRefund(id, payment, money);
		UUID job = ledger.insertJob(paymentId, id);
		var attempt = ledger.insertAttempt(job, payment.provider(), 1);

		events.append(id, paymentId, attempt.id(), "refund.created", Lifecycle.Refund.PENDING.name());

		return ledger.refund(id);
	}

	/** Reads one payment in merchant scope */
	public PaymentIntent payment(String merchant, UUID id) {
		return ledger.scopedPayment(id, merchant, false).orElseThrow(Payments::missing);
	}

	/** Reads one refund in merchant scope */
	public Refund refund(String merchant, UUID id) {
		return ledger.scopedRefund(id, merchant).orElseThrow(Payments::missing);
	}

	/** Reads the merchant-visible charge attempts and routing audit */
	public List<AttemptView> attempts(String merchant, UUID id) {
		payment(merchant, id);
		return ledger.chargeAttempts(id).stream().map(attempt -> new AttemptView(attempt, routes.decision(attempt.id()))).toList();
	}

	private UUID deduplicate(String merchant, Operation operation, String key, UUID id, String... fields) {
		if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
			throw new IllegalArgumentException("A valid Idempotency-Key is required");
		}

		var canonical = new StringBuilder();
		for (String field : fields) {
			canonical.append(field.length()).append(':').append(field);
		}

		String digest = Signatures.fingerprint(canonical.toString().getBytes(StandardCharsets.UTF_8));
		var stored = ledger.idempotency(merchant, operation, key, digest, id);
		if (!Signatures.equal(stored.digest(), digest)) {
			throw new Rejected(Rejected.Kind.CONFLICT, "Idempotency key already has a different request");
		}

		return stored.resourceId();
	}

	private static Rejected missing() {
		return new Rejected(Rejected.Kind.NOT_FOUND, "Resource not found");
	}
}
