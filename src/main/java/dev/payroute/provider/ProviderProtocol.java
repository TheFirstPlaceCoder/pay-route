package dev.payroute.provider;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import dev.payroute.domain.Money;
import dev.payroute.domain.ProviderId;
import dev.payroute.provider.PaymentProvider.Command;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Operation;
import dev.payroute.provider.PaymentProvider.Outcome;
import dev.payroute.provider.PaymentProvider.Webhook;

/** Wire mapping shared with the two sandbox processes */
public enum ProviderProtocol {
	NORTH(ProviderId.NORTHPAY, "/v1/charges", "/v1/refunds", "/v1/status/", "/v1/statement",
			"Idempotency-Key", "id", "operation", "amountMinor", "currency", "reference", "captureReference",
			"state", "eventId", "data", "token", "paymentId", "refundId",
			Map.of("booked", Outcome.SUCCESS, "declined", Outcome.DECLINED, "sealed", Outcome.NOT_PROCESSED,
					"absent", Outcome.ABSENT, "in_review", Outcome.PENDING)),
	RIVER(ProviderId.RIVERPAY, "/api/debits", "/api/credits", "/api/entries/", "/api/ledger",
			"X-Request-Token", "request_token", "kind", "units", "iso", "entry_no", "original_entry",
			"result_code", "notification_id", "entry", "instrument", "order_ref", "credit_ref",
			Map.of("00", Outcome.SUCCESS, "51", Outcome.DECLINED, "92", Outcome.NOT_PROCESSED,
					"94", Outcome.ABSENT, "99", Outcome.PENDING));

	private final ProviderId provider;
	private final String chargePath;
	private final String refundPath;
	private final String lookupPath;
	private final String statementPath;
	private final String keyHeader;
	private final String requestId;
	private final String kind;
	private final String amount;
	private final String currency;
	private final String reference;
	private final String capture;
	private final String state;
	private final String eventId;
	private final String eventData;
	private final String method;
	private final String paymentId;
	private final String refundId;
	private final Map<String, Outcome> outcomes;

	ProviderProtocol(ProviderId provider, String chargePath, String refundPath, String lookupPath, String statementPath,
			String keyHeader, String requestId, String kind, String amount, String currency, String reference,
			String capture, String state, String eventId, String eventData, String method, String paymentId,
			String refundId, Map<String, Outcome> outcomes) {
		this.provider = provider;
		this.chargePath = chargePath;
		this.refundPath = refundPath;
		this.lookupPath = lookupPath;
		this.statementPath = statementPath;
		this.keyHeader = keyHeader;
		this.requestId = requestId;
		this.kind = kind;
		this.amount = amount;
		this.currency = currency;
		this.reference = reference;
		this.capture = capture;
		this.state = state;
		this.eventId = eventId;
		this.eventData = eventData;
		this.method = method;
		this.paymentId = paymentId;
		this.refundId = refundId;
		this.outcomes = outcomes;
	}

	/**
	 * Returns the dialect for a sandbox provider
	 *
	 * @param id provider ID
	 * @return provider dialect
	 */
	public static ProviderProtocol of(ProviderId id) {
		return id == ProviderId.NORTHPAY ? NORTH : RIVER;
	}

	/**
	 * Returns the remote provider ID
	 *
	 * @return provider ID
	 */
	public ProviderId provider() {
		return provider;
	}

	/**
	 * Resolves the submit URI path
	 *
	 * @param operation requested operation
	 * @return path
	 */
	public String submitPath(Operation operation) {
		return operation == Operation.CHARGE ? chargePath : refundPath;
	}

	/**
	 * Resolves a lookup URI path
	 *
	 * @param id stable request identifier
	 * @return path
	 */
	public String lookupPath(UUID id) {
		return lookupPath + id;
	}

	/**
	 * Returns the ledger URI path
	 *
	 * @return path
	 */
	public String statementPath() {
		return statementPath;
	}

	/**
	 * Returns the remote idempotency header name
	 *
	 * @return header name
	 */
	public String keyHeader() {
		return keyHeader;
	}

	/**
	 * Serializes a gateway command
	 *
	 * @param command durable command
	 * @return request fields
	 */
	public Map<String, Object> encode(Command command) {
		var body = new HashMap<String, Object>();
		body.put(paymentId, command.paymentId().toString());
		body.put(amount, command.money().amountMinor());
		body.put(currency, command.money().currency());

		if (command.operation() == Operation.CHARGE) {
			body.put(method, command.methodToken());
		} else {
			body.put(refundId, command.refundId().toString());
			body.put(capture, command.captureReference());
		}

		return body;
	}

	/**
	 * Parses a simulator request
	 *
	 * @param headers HTTP headers
	 * @param body request JSON
	 * @param op operation
	 * @return command
	 */
	public Command decodeCommand(Map<String, String> headers, JsonNode body, Operation op) {
		var id = uuid(headers.get(keyHeader.toLowerCase(java.util.Locale.ROOT)));
		var pay = uuid(required(body, paymentId));
		if (!body.isObject() || body.size() != (op == Operation.CHARGE ? 4 : 5)) {
			throw new IllegalArgumentException("Invalid request shape");
		}

		if (op == Operation.CHARGE) {
			var token = required(body, method);
			if (!token.matches("tok_(card|wallet)_[A-Za-z0-9_-]{1,56}")) {
				throw new IllegalArgumentException("Invalid synthetic method");
			}
			return new Command(id, pay, null, money(body), token, null);
		}

		return new Command(id, pay, uuid(required(body, refundId)), money(body), null, required(body, capture));
	}

	/**
	 * Serializes ledger or webhook evidence
	 *
	 * @param evidence stored outcome
	 * @return response fields
	 */
	public Map<String, Object> encode(Evidence evidence) {
		var body = new HashMap<String, Object>();
		body.put(state, outcomes.entrySet().stream().filter(entry -> entry.getValue() == evidence.outcome())
				.findFirst().orElseThrow().getKey());
		body.put(requestId, evidence.requestId().toString());

		if (evidence.operation() != null) {
			body.put(kind, encodeOperation(evidence.operation()));
		}
		if (evidence.money() != null) {
			body.put(amount, evidence.money().amountMinor());
			body.put(currency, evidence.money().currency());
		}

		if (evidence.reference() != null) {
			body.put(reference, evidence.reference());
		}
		if (evidence.captureReference() != null) {
			body.put(capture, evidence.captureReference());
		}

		return body;
	}

	/**
	 * Validates the HTTP status and evidence schema
	 *
	 * @param status HTTP code
	 * @param body response
	 * @return evidence
	 */
	public Evidence decode(int status, JsonNode body) {
		var code = required(body, state);
		var outcome = outcomes.get(code);
		if (outcome == null || !accepts(status, outcome)) {
			throw new IllegalArgumentException("Unrecognized outcome");
		}

		var id = uuid(required(body, requestId));
		if (!outcome.terminal()) {
			return new Evidence(outcome, null, id, null, null, null, code);
		}

		var opCode = required(body, kind);
		var operation = opCode.equals(encodeOperation(Operation.CHARGE)) ? Operation.CHARGE
				: opCode.equals(encodeOperation(Operation.REFUND)) ? Operation.REFUND : null;
		if (operation == null) {
			throw new IllegalArgumentException("Invalid operation");
		}

		var ref = outcome == Outcome.SUCCESS ? required(body, reference) : null;
		var original = operation == Operation.REFUND ? required(body, capture) : null;
		if ((ref != null && !ref.matches("[A-Za-z0-9_-]{1,100}"))
				|| (original != null && !original.matches("[A-Za-z0-9_-]{1,100}"))) {
			throw new IllegalArgumentException("Invalid provider reference");
		}

		return new Evidence(outcome, operation, id, money(body), ref, original, code);
	}

	/**
	 * Serializes an event envelope
	 *
	 * @param id unique event ID
	 * @param evidence provider evidence
	 * @return webhook fields
	 */
	public Map<String, Object> envelope(String id, Evidence evidence) {
		return Map.of(eventId, id, eventData, encode(evidence));
	}

	/**
	 * Parses an authenticated envelope
	 *
	 * @param body signed event body
	 * @return provider event
	 */
	public Webhook decodeWebhook(JsonNode body) {
		var id = required(body, eventId);
		if (!body.isObject() || body.size() != 2 || !id.matches("[A-Za-z0-9_-]{1,100}")) {
			throw new IllegalArgumentException("Invalid event envelope");
		}

		return new Webhook(id, decode(200, body.path(eventData)));
	}

	/**
	 * Selects the provider's submit status
	 *
	 * @param outcome remote outcome
	 * @return HTTP status
	 */
	public int submitStatus(Outcome outcome) {
		return switch (outcome) {
			case SUCCESS -> this == NORTH ? 201 : 200;
			case DECLINED -> this == NORTH ? 402 : 422;
			case NOT_PROCESSED -> this == NORTH ? 503 : 409;
			default -> throw new IllegalArgumentException("Unsettled submit outcome");
		};
	}

	/**
	 * Validates a submission response against the provider's HTTP contract
	 *
	 * @param status HTTP status
	 * @param body response JSON
	 * @return confirmed evidence
	 * @throws IllegalArgumentException if the response status cannot establish the given outcome
	 */
	public Evidence decodeSubmit(int status, JsonNode body) {
		var evidence = decode(status, body);
		if (status != submitStatus(evidence.outcome())) {
			throw new IllegalArgumentException("Unexpected submission status");
		}

		return evidence;
	}

	/**
	 * Validates a lookup response. An absence is only recognized at the dedicated lookup endpoint
	 *
	 * @param status HTTP status
	 * @param body response JSON
	 * @return lookup evidence
	 * @throws IllegalArgumentException if the response status cannot establish the given outcome
	 */
	public Evidence decodeLookup(int status, JsonNode body) {
		var evidence = decode(status, body);
		int expected = evidence.outcome() == Outcome.ABSENT ? 404 : 200;
		if (status != expected) {
			throw new IllegalArgumentException("Unexpected lookup status");
		}

		return evidence;
	}

	private boolean accepts(int status, Outcome outcome) {
		return status == 200 || (outcome == Outcome.ABSENT ? status == 404
				: outcome.terminal() && status == submitStatus(outcome));
	}

	private String encodeOperation(Operation operation) {
		return this == NORTH ? operation.name() : operation == Operation.CHARGE ? "SALE" : "CREDIT";
	}

	private Money money(JsonNode body) {
		var value = body.path(amount);
		if (!value.isIntegralNumber() || !value.canConvertToLong()) {
			throw new IllegalArgumentException("Invalid amount");
		}

		return new Money(value.longValue(), required(body, currency));
	}

	private static String required(JsonNode body, String field) {
		if (body == null || !body.isObject()) {
			throw new IllegalArgumentException("Invalid provider object");
		}

		var node = body.path(field);
		if (!node.isTextual() || node.textValue().isEmpty()) {
			throw new IllegalArgumentException("Invalid provider field");
		}

		return node.textValue();
	}

	private static UUID uuid(String value) {
		if (value == null || !value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
			throw new IllegalArgumentException("Invalid request identity");
		}

		return UUID.fromString(value);
	}
}
