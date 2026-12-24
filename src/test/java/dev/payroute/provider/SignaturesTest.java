package dev.payroute.provider;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SignaturesTest {
	private static final String SECRET = "synthetic-test-key";
	private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
	private static final byte[] BODY = "{\"amount\":100,\"currency\":\"USD\"}".getBytes(StandardCharsets.UTF_8);

	@ParameterizedTest
	@ValueSource(ints = {-300, -1, 0, 1, 300})
	void shouldAcceptValidSignaturesInsideInclusiveWindow(int offset) {
		String timestamp = Long.toString(CLOCK.instant().getEpochSecond() + offset);

		assertDoesNotThrow(() -> Signatures.verify(CLOCK, SECRET, timestamp, Signatures.sign(SECRET, timestamp, BODY), BODY));
	}

	@ParameterizedTest
	@ValueSource(strings = {"1799999699", "1800000301", "01800000000", "+1800000000", "1800000000 ", "9999999999999"})
	void shouldRejectInvalidTimestampsEvenWithValidDigest(String timestamp) {
		assertThrows(Signatures.InvalidAuthentication.class,
				() -> Signatures.verify(CLOCK, SECRET, timestamp, Signatures.sign(SECRET, timestamp, BODY), BODY));
	}

	@Test
	void shouldBindSignatureToExactRawBodyBytes() {
		String timestamp = "1800000000";
		String signature = Signatures.sign(SECRET, timestamp, BODY);

		assertThrows(Signatures.InvalidAuthentication.class, () -> Signatures.verify(CLOCK, SECRET, timestamp, signature,
				("{ \"amount\":100,\"currency\":\"USD\"}").getBytes(StandardCharsets.UTF_8)));
		assertThrows(Signatures.InvalidAuthentication.class, () -> Signatures.verify(CLOCK, SECRET, timestamp, null, BODY));
		assertThrows(Signatures.InvalidAuthentication.class, () -> Signatures.verify(CLOCK, SECRET, null, signature, BODY));
	}

	@Test
	void shouldComputeKnownFingerprintAndCompareExactIdentifiers() {
		assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
				Signatures.fingerprint("abc".getBytes(StandardCharsets.UTF_8)));

		assertTrue(Signatures.equal("provider-a", "provider-a"));
		assertFalse(Signatures.equal("provider-a", "provider-b"));
		assertFalse(Signatures.equal("provider-a", "provider-a "));
		assertFalse(Signatures.equal("provider-a", null));
	}
}
