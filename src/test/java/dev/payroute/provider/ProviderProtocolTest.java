package dev.payroute.provider;

import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import dev.payroute.domain.Money;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Operation;
import dev.payroute.provider.PaymentProvider.Outcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProviderProtocolTest {
	private final ObjectMapper json = new ObjectMapper();

	@ParameterizedTest
	@CsvSource({"NORTH,201,booked,SUCCESS", "NORTH,402,declined,DECLINED", "NORTH,503,sealed,NOT_PROCESSED",
			"RIVER,200,00,SUCCESS", "RIVER,422,51,DECLINED", "RIVER,409,92,NOT_PROCESSED"})
	void shouldClassifyDocumentedProviderCodes(ProviderProtocol protocol, int status, String code, Outcome outcome) {
		UUID id = UUID.randomUUID();
		var input = new Evidence(outcome, Operation.CHARGE, id, new Money(100, "USD"),
				outcome == Outcome.SUCCESS ? "entry" : null, null, "");
		Evidence decoded = protocol.decode(status, json.valueToTree(protocol.encode(input)));

		assertEquals(id, decoded.requestId());
		assertEquals(outcome, decoded.outcome());
		assertEquals(code, decoded.reason());
	}

	@ParameterizedTest
	@EnumSource(ProviderProtocol.class)
	void shouldRejectUnrecognizedHttpOutcomeAndInvalidWebhookShape(ProviderProtocol protocol) {
		var success = new Evidence(Outcome.SUCCESS, Operation.REFUND, UUID.randomUUID(), new Money(100,"USD"),
				"refund-ref", "capture-ref", "");

		assertThrows(IllegalArgumentException.class, () -> protocol.decode(502, json.valueToTree(protocol.encode(success))));
		assertThrows(IllegalArgumentException.class, () -> protocol.decodeWebhook(json.valueToTree(protocol.envelope("bad id", success))));
		var valid = protocol.decodeWebhook(json.valueToTree(protocol.envelope("event-id", success)));

		assertEquals("capture-ref", valid.evidence().captureReference());
		assertEquals(Operation.REFUND, valid.evidence().operation());
	}
}
