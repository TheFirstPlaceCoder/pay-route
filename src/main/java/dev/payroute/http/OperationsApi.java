package dev.payroute.http;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import dev.payroute.application.ProviderRegistry;
import dev.payroute.application.Reconciliation;
import dev.payroute.application.Rejected;
import dev.payroute.application.WorkTransactions;
import dev.payroute.domain.ProviderId;
import dev.payroute.domain.RoutingPolicy;
import dev.payroute.persistence.RouteBook;
import dev.payroute.provider.PaymentProvider.Webhook;
import dev.payroute.provider.Signatures;

@RestController
@Profile("!simulator")
final class OperationsApi {
	private final ApiBoundary boundary;
	private final ProviderRegistry providers;
	private final WorkTransactions transactions;
	private final Reconciliation reconciliation;
	private final RouteBook routes;

	OperationsApi(ApiBoundary boundary, ProviderRegistry providers, WorkTransactions transactions,
			Reconciliation reconciliation, RouteBook routes) {
		this.boundary = boundary;
		this.providers = providers;
		this.transactions = transactions;
		this.reconciliation = reconciliation;
		this.routes = routes;
	}

	@PostMapping(path = "/api/v1/webhooks/{provider}", consumes = "application/json")
	Map<String, String> webhook(@PathVariable String provider,
			@RequestHeader(name = "X-PayRoute-Timestamp", required = false) String timestamp,
			@RequestHeader(name = "X-PayRoute-Signature", required = false) String signature, HttpServletRequest request) {
		ProviderId id = ProviderId.parse(provider);
		byte[] bytes = boundary.raw(request);
		Webhook event = providers.adapter(id).webhook(timestamp, signature, bytes);

		return Map.of("disposition", transactions.webhook(id, event, Signatures.fingerprint(bytes)));
	}

	@GetMapping("/api/v1/admin/routing")
	RoutingPolicy routing(@RequestHeader(name = "Authorization", required = false) String auth) {
		boundary.admin(auth);
		return routes.current();
	}

	@PutMapping(path = "/api/v1/admin/routing", consumes = "application/json")
	RoutingPolicy update(@RequestHeader(name = "Authorization", required = false) String auth, HttpServletRequest request) {
		boundary.admin(auth);
		var update = boundary.body(request, PolicyUpdate.class);
		if (update.strategy() == null || update.rules() == null || update.rules().stream().anyMatch(java.util.Objects::isNull)) {
			throw new IllegalArgumentException("Routing strategy and rules are required");
		}

		if (routes.current().version() != update.expectedVersion()) {
			throw new Rejected(Rejected.Kind.CONFLICT, "Routing policy version has changed");
		}

		var next = new RoutingPolicy(update.expectedVersion() + 1, update.strategy(), update.rules());
		if (!routes.publish(next)) {
			throw new Rejected(Rejected.Kind.CONFLICT, "Routing policy version has changed");
		}

		return next;
	}

	@GetMapping("/api/v1/admin/reconciliation/cases")
	Object cases(@RequestHeader(name = "Authorization", required = false) String auth) {
		boundary.admin(auth);
		return reconciliation.cases();
	}

	@GetMapping("/api/v1/admin/reconciliation/pending")
	Object pending(@RequestHeader(name = "Authorization", required = false) String auth) {
		boundary.admin(auth);
		return reconciliation.pending();
	}

	@PostMapping("/api/v1/admin/reconciliation/{attempt}/recheck")
	ResponseEntity<Void> recheck(@RequestHeader(name = "Authorization", required = false) String auth, @PathVariable UUID attempt) {
		boundary.admin(auth);
		transactions.recheck(attempt);
		return ResponseEntity.accepted().build();
	}

	@GetMapping("/api/v1/admin/reconciliation/statement/{provider}")
	Reconciliation.Report statement(@RequestHeader(name = "Authorization", required = false) String auth, @PathVariable String provider) {
		boundary.admin(auth);
		return reconciliation.report(ProviderId.parse(provider));
	}

	record PolicyUpdate(long expectedVersion, RoutingPolicy.Strategy strategy, List<RoutingPolicy.Rule> rules) {}
}
