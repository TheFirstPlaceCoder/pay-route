package dev.payroute.application;

import java.net.URI;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Validated sandbox configuration loaded once per process */
@ConfigurationProperties("payroute")
public record GatewaySettings(URI northUrl, URI riverUrl, String demoCredential, String secondCredential,
		String adminCredential, String northSecret, String riverSecret, boolean northLookupEnabled, boolean workerEnabled,
		long leaseMs, long retryMs, int maxLookups, long httpTimeoutMs) {
	/** Validates credentials, provider origins and the timeout hierarchy */
	public GatewaySettings {
		for (URI uri : new URI[] {northUrl, riverUrl}) {
			if (uri == null || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
					|| uri.getFragment() != null || !Set.of("http", "https").contains(uri.getScheme())
					|| !Set.of("", "/").contains(uri.getPath())) {
				throw new IllegalArgumentException("Provider origin is invalid");
			}
		}

		var secrets = java.util.Arrays.asList(demoCredential, secondCredential, adminCredential, northSecret, riverSecret);
		if (secrets.stream().distinct().count() != secrets.size() || secrets.stream().anyMatch(value -> value == null || !value.matches("[A-Za-z0-9_-]{16,128}"))) {
			throw new IllegalArgumentException("Provide distinct sandbox credentials and webhook secrets");
		}

		if (httpTimeoutMs < 25 || httpTimeoutMs > 5_000 || leaseMs < httpTimeoutMs * 6
				|| retryMs < 20 || retryMs > 10_000 || maxLookups < 1 || maxLookups > 30) {
			throw new IllegalArgumentException("Invalid worker duration or recovery budget");
		}
	}

	@Override
	public String toString() {
		return "GatewaySettings[redacted]";
	}
}
