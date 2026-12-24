package dev.payroute.simulator;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import dev.payroute.domain.Money;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Outcome;
import dev.payroute.provider.Signatures;

@RestController
@RequestMapping("/__control")
@Profile("simulator & (dev | test)")
final class SimulatorControls {
	private final SimulatorHttp http;
	private final SimulatorLedger ledger;
	private final ObjectMapper json;
	private final String key;
	private final String secret;

	SimulatorControls(SimulatorHttp http, SimulatorLedger ledger, ObjectMapper json,
			@Value("${simulator.control-key}") String key, @Value("${simulator.secret}") String secret) {
		if (key.length() < 16 || secret.length() < 16 || key.equals(secret)) {
			throw new IllegalArgumentException("Simulator controls require distinct credentials");
		}
		this.http = http;
		this.ledger = ledger;
		this.json = json;
		this.key = key;
		this.secret = secret;
	}

	@PutMapping("/mode/{mode}")
	Map<String, String> mode(@RequestHeader(name = "X-Control-Key", required = false) String supplied, @PathVariable FaultMode mode) {
		authorize(supplied);
		http.setMode(mode);
		return Map.of("mode", mode.name());
	}

	@PutMapping("/statement/{fault}")
	Map<String, String> statement(@RequestHeader(name = "X-Control-Key", required = false) String supplied,
			@PathVariable SimulatorHttp.StatementFault fault) {
		authorize(supplied);
		http.setStatementFault(fault);
		return Map.of("statementFault", fault.name());
	}

	@GetMapping("/ledger")
	Object ledger(@RequestHeader(name = "X-Control-Key", required = false) String supplied) {
		authorize(supplied);

		var entries = http.recorded();
		return Map.of("entries", entries, "chargeEffects", entries.stream()
				.filter(e -> e.outcome() == Outcome.SUCCESS && e.operation().name().equals("CHARGE")).count(),
				"refundEffects", entries.stream().filter(e -> e.outcome() == Outcome.SUCCESS && e.operation().name().equals("REFUND")).count());
	}

	@GetMapping("/webhook/{requestId}/{eventId}")
	Map<String, Object> webhook(@RequestHeader(name = "X-Control-Key", required = false) String supplied,
			@PathVariable UUID requestId, @PathVariable String eventId, @RequestParam(required = false) Long timestamp,
			@RequestParam(required = false) Long amount, @RequestParam(required = false) Outcome outcome)
			throws JsonProcessingException {
		authorize(supplied);
		var actual = ledger.lookup(requestId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
		if (amount != null || outcome != null) {
			var chosen = outcome == null ? actual.outcome() : outcome;
			actual = new Evidence(chosen, actual.operation(), actual.requestId(),
					amount == null ? actual.money() : new Money(amount, actual.money().currency()),
					chosen == Outcome.SUCCESS ? actual.reference() : null, actual.captureReference(), actual.reason());
		}

		String epoch = Long.toString(timestamp == null ? Instant.now().getEpochSecond() : timestamp);
		byte[] raw = json.writeValueAsBytes(ledger.protocol().envelope(eventId, actual));
		return Map.of("timestamp", epoch, "signature", Signatures.sign(secret, epoch, raw),
				"body", new String(raw, java.nio.charset.StandardCharsets.UTF_8));
	}

	private void authorize(String supplied) {
		if (!Signatures.equal(key, supplied)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		}
	}
}
