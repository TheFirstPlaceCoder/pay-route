package dev.payroute.simulator;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Operation;
import dev.payroute.provider.PaymentProvider.Outcome;

@RestController
@Profile("simulator")
final class SimulatorHttp {
	private final SimulatorLedger ledger;
	private final long latencyMs;
	private final long faultDelayMs;
	private volatile FaultMode mode = FaultMode.HEALTHY;
	private volatile StatementFault statementFault = StatementFault.NONE;

	enum StatementFault { NONE, DUPLICATE, MISSING, AMOUNT_MISMATCH }

	SimulatorHttp(SimulatorLedger ledger, @Value("${simulator.latency-ms}") long latencyMs,
			@Value("${simulator.fault-delay-ms}") long faultDelayMs) {
		if (latencyMs < 0 || latencyMs > 500 || faultDelayMs < 100 || faultDelayMs > 15_000) {
			throw new IllegalArgumentException("Invalid simulator delays");
		}
		this.ledger = ledger;
		this.latencyMs = latencyMs;
		this.faultDelayMs = faultDelayMs;
	}

	void setMode(FaultMode mode) {
		this.mode = mode;
	}

	void setStatementFault(StatementFault fault) {
		this.statementFault = fault;
	}

	@PostMapping({"/v1/charges", "/v1/refunds", "/api/debits", "/api/credits"})
	Object submit(jakarta.servlet.http.HttpServletRequest request, @RequestHeader Map<String, String> headers,
			@RequestBody JsonNode body, HttpServletResponse response) throws IOException, InterruptedException {
		var protocol = ledger.protocol();
		var path = request.getRequestURI();
		var operation = path.equals(protocol.submitPath(Operation.CHARGE)) ? Operation.CHARGE : Operation.REFUND;
		requirePath(path, protocol.submitPath(operation));

		FaultMode before = mode;
		var command = protocol.decodeCommand(headers, body, operation);
		Thread.sleep(latencyMs);

		if (before == FaultMode.BEFORE_TIMEOUT) {
			Thread.sleep(faultDelayMs);
			response.setStatus(504);
			return Map.of("error", "request not completed");
		}

		var evidence = ledger.submit(command, before);
		switch (before) {
			case AFTER_TIMEOUT -> Thread.sleep(faultDelayMs);
			case AFTER_DISCONNECT -> {
				response.setStatus(200);
				response.setHeader("Connection", "close");
				response.setContentType("application/json");
				response.setContentLength(150);
				response.getOutputStream().write(new byte[] {'{'});
				response.flushBuffer();
				response.getOutputStream().close();
				return null;
			}
			case AMBIGUOUS_5XX -> {
				response.setStatus(502);
				return Map.of("error", "upstream disconnected");
			}
			case MALFORMED -> {
				response.setStatus(200);
				response.setContentType("application/json");
				return "{broken";
			}
			default -> { }
		}

		response.setStatus(protocol.submitStatus(evidence.outcome()));
		return protocol.encode(evidence);
	}

	@GetMapping({"/v1/status/{id}", "/api/entries/{id}"})
	Object lookup(jakarta.servlet.http.HttpServletRequest request, @PathVariable UUID id,
			HttpServletResponse response) throws InterruptedException {
		var protocol = ledger.protocol();
		requirePath(request.getRequestURI(), protocol.lookupPath(id));
		Thread.sleep(latencyMs);
		if (mode.holdsLookup()) {
			return protocol.encode(new Evidence(Outcome.PENDING, null, id, null, null, null, "Lookup pending"));
		}

		var stored = ledger.lookup(id);
		if (stored.isEmpty()) {
			response.setStatus(404);
		}
		return protocol.encode(stored.orElse(new Evidence(Outcome.ABSENT, null, id, null, null, null, "Lookup absent")));
	}

	@GetMapping({"/v1/statement", "/api/ledger"})
	Object statement(jakarta.servlet.http.HttpServletRequest request) {
		var protocol = ledger.protocol();
		requirePath(request.getRequestURI(), protocol.statementPath());

		var evidence = new java.util.ArrayList<>(ledger.statement());
		if (!evidence.isEmpty()) {
			var first = evidence.getFirst();
			switch (statementFault) {
				case DUPLICATE -> evidence.add(first);
				case MISSING -> evidence.removeFirst();
				case AMOUNT_MISMATCH -> evidence.replaceAll(item -> {
					long original = item.money().amountMinor();
					long changed = original == dev.payroute.domain.Money.MAX_AMOUNT ? original - 1 : original + 1;
					return new Evidence(item.outcome(), item.operation(), item.requestId(),
							new dev.payroute.domain.Money(changed, item.money().currency()), item.reference(),
							item.captureReference(), item.reason());
				});
				case NONE -> { }
			}
		}

		return evidence.stream().map(protocol::encode).toList();
	}

	List<Evidence> recorded() {
		return ledger.statement();
	}

	@org.springframework.web.bind.annotation.ExceptionHandler(IllegalArgumentException.class)
	org.springframework.http.ProblemDetail invalid() {
		return org.springframework.http.ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid simulator request");
	}

	private static void requirePath(String actual, String expected) {
		if (!expected.equals(actual)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		}
	}
}
