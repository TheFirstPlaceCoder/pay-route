package dev.payroute.http;

import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.payroute.application.Payments;
import dev.payroute.application.ProviderRegistry;
import dev.payroute.domain.Lifecycle;
import dev.payroute.domain.ProviderId;
import dev.payroute.persistence.RouteBook;
import dev.payroute.persistence.StoreModels.AttemptView;
import dev.payroute.persistence.StoreModels.PaymentIntent;
import dev.payroute.persistence.StoreModels.Refund;

@RestController
@Profile("!simulator")
@RequestMapping("/api/v1")
final class PaymentApi {
	private final ApiBoundary boundary;
	private final Payments payments;
	private final RouteBook routes;
	private final ProviderRegistry providers;

	PaymentApi(ApiBoundary boundary, Payments payments, RouteBook routes, ProviderRegistry providers) {
		this.boundary = boundary;
		this.payments = payments;
		this.routes = routes;
		this.providers = providers;
	}

	@PostMapping(path = "/payments", consumes = "application/json")
	ResponseEntity<PaymentView> create(@RequestHeader(name = "Authorization", required = false) String auth,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		String merchant = boundary.merchant(auth);
		CreatePayment body = boundary.body(request, CreatePayment.class);

		var payment = payments.create(merchant, key, body.amountMinor(), body.currency(), body.paymentMethodToken(), body.merchantReference());

		return ResponseEntity.accepted().location(URI.create("/api/v1/payments/" + payment.id())).body(PaymentView.of(payment));
	}

	@GetMapping("/payments/{id}")
	PaymentView payment(@RequestHeader(name = "Authorization", required = false) String auth, @PathVariable UUID id) {
		return PaymentView.of(payments.payment(boundary.merchant(auth), id));
	}

	@GetMapping("/payments/{id}/attempts")
	List<AttemptView> attempts(@RequestHeader(name = "Authorization", required = false) String auth, @PathVariable UUID id) {
		return payments.attempts(boundary.merchant(auth), id);
	}

	@PostMapping(path = "/payments/{id}/refunds", consumes = "application/json")
	ResponseEntity<RefundView> refund(@RequestHeader(name = "Authorization", required = false) String auth,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, @PathVariable UUID id,
			HttpServletRequest request) {
		String merchant = boundary.merchant(auth);
		CreateRefund body = boundary.body(request, CreateRefund.class);

		var refund = payments.createRefund(merchant, id, key, body.amountMinor());

		return ResponseEntity.accepted().location(URI.create("/api/v1/refunds/" + refund.id())).body(RefundView.of(refund));
	}

	@GetMapping("/refunds/{id}")
	RefundView refund(@RequestHeader(name = "Authorization", required = false) String auth, @PathVariable UUID id) {
		return RefundView.of(payments.refund(boundary.merchant(auth), id));
	}

	@GetMapping("/providers")
	Object providers(@RequestHeader(name = "Authorization", required = false) String auth) {
		boundary.merchant(auth);
		var policy = routes.current();
		var health = providers.health();

		return Map.of("policyVersion", policy.version(), "strategy", policy.strategy(), "providers",
				Arrays.stream(ProviderId.values()).map(id -> {
					var rule = policy.rules().stream().filter(r -> r.provider() == id).findFirst();
					return Map.of("provider", id, "enabled", rule.isPresent() && rule.get().enabled(),
							"rules", rule.stream().toList(), "health", health.get(id),
							"capabilities", providers.adapter(id).capabilities());
				}).toList());
	}

	record CreatePayment(long amountMinor, String currency, String paymentMethodToken, String merchantReference) {}

	record CreateRefund(long amountMinor) {}

	record PaymentView(UUID id, long amountMinor, String currency, String merchantReference, Lifecycle.Payment status,
			ProviderId provider, String providerReference, long capturedMinor, long refundedMinor, long reservedMinor,
			Instant createdAt, Instant updatedAt) {
		static PaymentView of(PaymentIntent payment) {
			return new PaymentView(payment.id(), payment.money().amountMinor(), payment.money().currency(), payment.merchantReference(),
					payment.status(), payment.provider(), payment.providerReference(), payment.capturedMinor(), payment.refundedMinor(),
					payment.reservedMinor(), payment.createdAt(), payment.updatedAt());
		}
	}

	record RefundView(UUID id, UUID paymentId, long amountMinor, String currency, Lifecycle.Refund status,
			ProviderId provider, String providerReference, Instant createdAt, Instant updatedAt) {
		static RefundView of(Refund refund) {
			return new RefundView(refund.id(), refund.paymentId(), refund.money().amountMinor(), refund.money().currency(),
					refund.status(), refund.provider(), refund.providerReference(), refund.createdAt(), refund.updatedAt());
		}
	}
}
