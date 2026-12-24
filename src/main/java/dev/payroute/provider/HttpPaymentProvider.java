package dev.payroute.provider;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;

import dev.payroute.domain.ProviderId;

/** Bounded HTTP transport for a sandbox protocol. The caller owns the HTTP client */
public final class HttpPaymentProvider implements PaymentProvider {
	private static final int OPERATION_LIMIT = 16_384;
	private static final int STATEMENT_LIMIT = 4_194_304;

	private final ProviderProtocol protocol;
	private final URI base;
	private final String secret;
	private final Clock clock;
	private final CloseableHttpClient client;
	private final ObjectMapper json;
	private final ScheduledExecutorService deadlines;
	private final long timeoutMs;
	private final Capabilities capabilities;

	/**
	 * Creates an adapter for a configured base URI
	 *
	 * @param protocol provider wire contract
	 * @param base base URL without a trailing slash
	 * @param secret webhook authentication secret
	 * @param clock timestamp source
	 * @param client shared managed HTTP client
	 * @param json application JSON codec
	 * @param deadlines managed request deadline scheduler
	 * @param timeoutMs maximum wall-clock duration for one exchange
	 * @param capabilities provider recovery guarantees
	 */
	public HttpPaymentProvider(ProviderProtocol protocol, URI base, String secret, Clock clock,
			CloseableHttpClient client, ObjectMapper json, ScheduledExecutorService deadlines, long timeoutMs, Capabilities capabilities) {
		this.protocol = protocol;
		this.base = base;
		this.secret = secret;
		this.clock = clock;
		this.client = client;
		this.json = json;
		this.deadlines = deadlines;
		this.timeoutMs = timeoutMs;
		this.capabilities = capabilities;
	}

	@Override
	public ProviderId id() {
		return protocol.provider();
	}

	@Override
	public Capabilities capabilities() {
		return capabilities;
	}

	@Override
	public Evidence submit(Command command) {
		var request = new HttpPost(base.resolve(protocol.submitPath(command.operation())));
		request.setHeader(protocol.keyHeader(), command.requestId().toString());

		try {
			request.setEntity(new StringEntity(json.writeValueAsString(protocol.encode(command)), ContentType.APPLICATION_JSON));
			return exchange(request, true);
		} catch (IOException ex) {
			return Evidence.unknown("REQUEST_ENCODING");
		}
	}

	@Override
	public Evidence lookup(Command command) {
		return exchange(new HttpGet(base.resolve(protocol.lookupPath(command.requestId()))), false);
	}

	@Override
	public List<Evidence> statement() {
		var request = new HttpGet(base.resolve(protocol.statementPath()));
		try {
			return timed(request, response -> {
				if (response.getCode() != 200 || response.getEntity() == null) {
					throw new IOException("Statement unavailable");
				}
				var body = parse(response.getEntity().getContent().readNBytes(STATEMENT_LIMIT + 1), STATEMENT_LIMIT);
				if (!body.isArray()) {
					throw new IOException("Invalid statement");
				}
				var entries = new ArrayList<Evidence>(body.size());
				for (JsonNode item : body) {
					entries.add(protocol.decode(200, item));
				}
				return List.copyOf(entries);
			});
		} catch (IOException | IllegalArgumentException ex) {
			throw new IllegalStateException("Provider statement unavailable", ex);
		}
	}

	@Override
	public Webhook webhook(String timestamp, String signature, byte[] body) {
		Signatures.verify(clock, secret, timestamp, signature, body);

		try {
			return protocol.decodeWebhook(parse(body, OPERATION_LIMIT));
		} catch (IOException ex) {
			throw new IllegalArgumentException("Invalid event JSON", ex);
		}
	}

	private Evidence exchange(HttpUriRequestBase request, boolean submission) {
		try {
			return timed(request, response -> {
				if (response.getEntity() == null) {
					return Evidence.unknown("HTTP_" + response.getCode());
				}
				try {
					var bytes = response.getEntity().getContent().readNBytes(OPERATION_LIMIT + 1);
					var body = parse(bytes, OPERATION_LIMIT);
					return submission ? protocol.decodeSubmit(response.getCode(), body) : protocol.decodeLookup(response.getCode(), body);
				} catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException ex) {
					return Evidence.unknown("INVALID_PROVIDER_RESPONSE");
				}
			});
		} catch (IOException ex) {
			return Evidence.unknown(ex instanceof java.net.SocketTimeoutException || request.isCancelled() ? "TRANSPORT_TIMEOUT" : "TRANSPORT_FAILURE");
		}
	}

	private <T> T timed(HttpUriRequestBase request, org.apache.hc.core5.http.io.HttpClientResponseHandler<T> handler)
			throws IOException {
		var deadline = deadlines.schedule(request::cancel, timeoutMs, TimeUnit.MILLISECONDS);
		try {
			return client.execute(request, handler);
		} finally {
			deadline.cancel(false);
		}
	}

	private JsonNode parse(byte[] bytes, int limit) throws IOException {
		if (bytes.length > limit) {
			throw new IllegalArgumentException("Provider content exceeds limit");
		}

		return json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
				.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
	}
}
