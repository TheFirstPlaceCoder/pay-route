package dev.payroute.http;

import java.io.IOException;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import dev.payroute.application.GatewaySettings;
import dev.payroute.application.Rejected;
import dev.payroute.provider.Signatures;

@Component
@Profile("!simulator")
final class ApiBoundary {
	private static final int MAX_BODY = 16_384;

	private final GatewaySettings settings;
	private final ObjectMapper json;

	ApiBoundary(GatewaySettings settings, ObjectMapper json) {
		this.settings = settings;
		this.json = json;
	}

	String merchant(String header) {
		String token = bearer(header);
		if (Signatures.equal(settings.demoCredential(), token)) {
			return "demo";
		}
		if (Signatures.equal(settings.secondCredential(), token)) {
			return "demo-two";
		}

		throw unauthorized();
	}

	void admin(String header) {
		if (!Signatures.equal(settings.adminCredential(), bearer(header))) {
			throw unauthorized();
		}
	}

	byte[] raw(HttpServletRequest request) {
		if (request.getContentLengthLong() > MAX_BODY) {
			throw tooLarge();
		}
		try {
			byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
			if (body.length > MAX_BODY) {
				throw tooLarge();
			}
			return body;
		} catch (IOException ex) {
			throw new IllegalArgumentException("Cannot read request body", ex);
		}
	}

	<T> T body(HttpServletRequest request, Class<T> type) {
		byte[] raw = raw(request);

		try {
			T decoded = json.readerFor(type).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(raw);
			if (decoded == null) {
				throw new IllegalArgumentException("Request body is required");
			}
			return decoded;
		} catch (IOException ex) {
			throw new IllegalArgumentException("Invalid request JSON", ex);
		}
	}

	private static String bearer(String header) {
		return header != null && header.startsWith("Bearer ") ? header.substring(7) : null;
	}

	private static Rejected unauthorized() {
		return new Rejected(Rejected.Kind.UNAUTHENTICATED, "Valid sandbox credentials are required");
	}

	private static Rejected tooLarge() {
		return new Rejected(Rejected.Kind.CONTENT_TOO_LARGE, "Request exceeds the body limit");
	}
}
