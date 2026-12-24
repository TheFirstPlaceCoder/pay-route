package dev.payroute.provider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Signs the canonical ASCII timestamp, one dot, and exact HTTP body bytes */
public final class Signatures {
	private static final HexFormat HEX = HexFormat.of();
	private static final long WINDOW_SECONDS = 300;

	/** Indicates that a webhook failed timestamp or signature verification */
	public static final class InvalidAuthentication extends IllegalArgumentException {
		private InvalidAuthentication() {
			super("Invalid webhook authentication");
		}
	}

	private Signatures() {}

	/**
	 * Computes the canonical webhook authentication code
	 *
	 * @param secret configured UTF-8 secret
	 * @param timestamp canonical decimal epoch seconds
	 * @param body raw HTTP request bytes
	 * @return lowercase hexadecimal HMAC-SHA256
	 */
	public static String sign(String secret, String timestamp, byte[] body) {
		try {
			var mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
			return HEX.formatHex(mac.doFinal(body));
		} catch (java.security.GeneralSecurityException ex) {
			throw new IllegalStateException("Cannot initialize HmacSHA256", ex);
		}
	}

	/**
	 * Rejects missing, expired or invalid webhook authentication
	 *
	 * @param clock application clock
	 * @param secret configured webhook secret
	 * @param timestamp original timestamp header
	 * @param signature original signature header
	 * @param body raw body
	 * @throws IllegalArgumentException if the signature or timestamp is invalid
	 */
	public static void verify(Clock clock, String secret, String timestamp, String signature, byte[] body) {
		if (timestamp == null || !timestamp.matches("[1-9][0-9]{0,11}") || signature == null
				|| !signature.matches("[a-f0-9]{64}")) {
			throw new InvalidAuthentication();
		}

		long now = clock.instant().getEpochSecond();
		long at = Long.parseLong(timestamp);
		if (at < now - WINDOW_SECONDS || at > now + WINDOW_SECONDS || !equal(sign(secret, timestamp, body), signature)) {
			throw new InvalidAuthentication();
		}
	}

	/**
	 * Compares UTF-8 values through the JDK constant-time digest comparison
	 *
	 * @param expected expected value
	 * @param actual received value, possibly null
	 * @return whether both values are equal
	 */
	public static boolean equal(String expected, String actual) {
		return actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
				actual.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * Computes a request fingerprint for equality detection
	 *
	 * @param data bytes of the canonical request
	 * @return lowercase hexadecimal SHA-256 digest
	 */
	public static String fingerprint(byte[] data) {
		try {
			return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("Cannot initialize SHA-256", ex);
		}
	}
}
