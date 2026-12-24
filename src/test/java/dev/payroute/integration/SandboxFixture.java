package dev.payroute.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import dev.payroute.PayRoute;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

final class SandboxFixture implements AutoCloseable {
	static final String DEMO = "synthetic-demo-key-1234";
	static final String SECOND = "synthetic-other-key-1234";
	static final String ADMIN = "synthetic-admin-key-1234";
	private static final String CONTROL = "synthetic-controls-1234";
	private static final String NORTH_SECRET = "synthetic-north-key-1234";
	private static final String RIVER_SECRET = "synthetic-river-key-1234";

	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(4)).build();
	private final ObjectMapper json = new ObjectMapper();
	private final String jdbc;
	private final String dbUser;
	private final String dbPassword;
	private final String kafka;
	private ConfigurableApplicationContext north;
	private ConfigurableApplicationContext river;
	private ConfigurableApplicationContext gateway;
	private final Path dataDirectory;

	SandboxFixture(Path dataDirectory, String jdbc, String dbUser, String dbPassword, String kafka) {
		this.dataDirectory = dataDirectory;
		this.jdbc = jdbc;
		this.dbUser = dbUser;
		this.dbPassword = dbPassword;
		this.kafka = kafka;
	}

	void start() {
		north = simulator("northpay", NORTH_SECRET);
		river = simulator("riverpay", RIVER_SECRET);
		startGateway(true);
	}

	void startGateway(boolean worker) {
		startGateway(worker, true);
	}

	void startGateway(boolean worker, boolean northLookup) {
		closeGateway();
		gateway = context().run("--server.port=0", "--server.address=127.0.0.1", "--logging.structured.format.console=",
				"--spring.datasource.url=" + jdbc, "--spring.datasource.username=" + dbUser,
				"--spring.datasource.password=" + dbPassword, "--spring.kafka.bootstrap-servers=" + kafka,
				"--spring.kafka.admin.operation-timeout=5s",
				"--payroute.north-url=" + origin(north), "--payroute.river-url=" + origin(river),
				"--payroute.demo-credential=" + DEMO, "--payroute.second-credential=" + SECOND, "--payroute.admin-credential=" + ADMIN,
				"--payroute.north-secret=" + NORTH_SECRET, "--payroute.river-secret=" + RIVER_SECRET,
				"--payroute.north-lookup-enabled=" + northLookup, "--payroute.worker-enabled=" + worker, "--payroute.lease-ms=5000", "--payroute.http-timeout-ms=650",
				"--payroute.retry-ms=130", "--payroute.max-lookups=4");
	}

	void restartNorth() {
		north.close();
		north = simulator("northpay", NORTH_SECRET);
		startGateway(true);
	}

	<T> T bean(Class<T> type) {
		return gateway.getBean(type);
	}

	JsonNode api(String method, String path, Object payload, int expected, String credential, String key) {
		var headers = new java.util.HashMap<String, String>();
		if (credential != null) {
			headers.put("Authorization", "Bearer " + credential);
		}
		if (key != null) {
			headers.put("Idempotency-Key", key);
		}

		return request(gateway, method, "/api/v1" + path, payload, headers, expected);
	}

	JsonNode control(boolean isNorth, String method, String path) {
		return request(isNorth ? north : river, method, "/__control" + path, null, Map.of("X-Control-Key", CONTROL), 200);
	}

	JsonNode nativeNorth(String method, String path, Object payload, String requestId, int expected) {
		return request(north, method, path, payload, Map.of("Idempotency-Key", requestId), expected);
	}

	void mode(boolean isNorth, String mode) {
		control(isNorth, "PUT", "/mode/" + mode);
	}

	JsonNode submit(String key, long amount, int expected) {
		return api("POST", "/payments", Map.of("amountMinor", amount, "currency", "USD", "paymentMethodToken", "tok_card_test",
				"merchantReference", key), expected, DEMO, key);
	}

	JsonNode pay(UUID id) {
		return api("GET", "/payments/" + id, null, 200, DEMO, null);
	}

	JsonNode attempt(UUID id, int index) {
		return api("GET", "/payments/" + id + "/attempts", null, 200, DEMO, null).get(index);
	}

	JsonNode refund(UUID payment, String key, long amount, int expected) {
		return api("POST", "/payments/" + payment + "/refunds", Map.of("amountMinor", amount), expected, DEMO, key);
	}

	JsonNode refund(UUID id) {
		return api("GET", "/refunds/" + id, null, 200, DEMO, null);
	}

	JsonNode waitStatus(Supplier<JsonNode> value, String status) {
		return await().atMost(Duration.ofSeconds(18)).pollInterval(Duration.ofMillis(75))
				.until(value::get, result -> result.path("status").asText().equals(status));
	}

	JsonNode event(UUID attempt, String eventIdWithQuery) {
		return control(true, "GET", "/webhook/" + attempt + "/" + eventIdWithQuery);
	}

	JsonNode webhook(JsonNode event, String signatureOverride, int expected) {
		return request(gateway, "POST", "/api/v1/webhooks/northpay", event.path("body").asText(),
				Map.of("X-PayRoute-Timestamp", event.path("timestamp").asText(),
						"X-PayRoute-Signature", signatureOverride == null ? event.path("signature").asText() : signatureOverride), expected);
	}

	JsonNode webhookRaw(String body, String timestamp, int expected) {
		return request(gateway, "POST", "/api/v1/webhooks/northpay", body,
				Map.of("X-PayRoute-Timestamp", timestamp, "X-PayRoute-Signature",
						dev.payroute.provider.Signatures.sign(NORTH_SECRET, timestamp, body.getBytes(java.nio.charset.StandardCharsets.UTF_8))),
				expected);
	}

	long effects(boolean isNorth, String field) {
		return control(isNorth, "GET", "/ledger").path(field).asLong();
	}

	static UUID id(JsonNode node) {
		return UUID.fromString(node.path("id").asText());
	}

	private JsonNode request(ConfigurableApplicationContext app, String method, String path, Object payload,
			Map<String, String> headers, int expected) {
		try {
			var builder = HttpRequest.newBuilder(URI.create(origin(app) + path)).timeout(Duration.ofSeconds(15));
			headers.forEach(builder::header);
			var body = HttpRequest.BodyPublishers.noBody();
			if (payload != null) {
				builder.header("Content-Type", "application/json");
				body = HttpRequest.BodyPublishers.ofString(payload instanceof String text ? text : json.writeValueAsString(payload));
			}
			var result = http.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
			if (expected != 0) {
				assertEquals(expected, result.statusCode(), () -> method + " " + path + " " + result.body());
			}
			return result.body().isEmpty() ? json.createObjectNode() : json.readTree(result.body());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new AssertionError("Test HTTP request interrupted", ex);
		} catch (java.io.IOException ex) {
			throw new AssertionError("Test HTTP request failed: " + path, ex);
		}
	}

	private static String origin(ConfigurableApplicationContext app) {
		return "http://127.0.0.1:" + ((ServletWebServerApplicationContext) app).getWebServer().getPort();
	}

	private ConfigurableApplicationContext simulator(String provider, String secret) {
		return context().profiles("simulator", "test").run("--server.port=0", "--server.address=127.0.0.1",
				"--logging.structured.format.console=", "--simulator.provider=" + provider,
				"--simulator.data-file=" + dataDirectory.resolve(provider + ".json"), "--simulator.control-key=" + CONTROL,
				"--simulator.secret=" + secret, "--simulator.fault-delay-ms=1400");
	}

	private static SpringApplicationBuilder context() {
		return new SpringApplicationBuilder(PayRoute.class).properties("spring.main.banner-mode=off", "logging.level.root=WARN", "logging.level.org.apache.kafka=ERROR");
	}

	private void closeGateway() {
		if (gateway != null) {
			gateway.close();
			gateway = null;
		}
	}

	@Override
	public void close() {
		closeGateway();
		if (river != null) {
			river.close();
		}
		if (north != null) {
			north.close();
		}
		http.close();
	}
}
