package dev.payroute.provider;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.Test;

import dev.payroute.domain.Money;
import dev.payroute.provider.PaymentProvider.Capabilities;
import dev.payroute.provider.PaymentProvider.Command;
import dev.payroute.provider.PaymentProvider.Outcome;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HttpTransportIT {
	@Test
	void shouldReturnUnknownWhenTcpPeerResetsAfterReceivingTheCharge() throws Exception {
		try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
				var execution = Executors.newSingleThreadExecutor();
				var deadlines = Executors.newSingleThreadScheduledExecutor();
				var client = HttpClients.custom().disableAutomaticRetries()
						.setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofSeconds(2)).build())
						.build()) {
			listener.setSoTimeout(3_000);
			var input = execution.submit(() -> {
				try (var socket = listener.accept()) {
					socket.setSoTimeout(2_000);
					InputStream stream = socket.getInputStream();
					String headers = readHeaders(stream);
					int length = headers.lines()
							.filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
							.mapToInt(line -> Integer.parseInt(line.substring(line.indexOf(':') + 1).strip()))
							.findFirst().orElseThrow();
					stream.readNBytes(length);
					socket.setSoLinger(true, 0);
					return headers;
				}
			});

			var adapter = new HttpPaymentProvider(ProviderProtocol.NORTH, URI.create("http://127.0.0.1:" + listener.getLocalPort()),
					"test-transport-secret", Clock.systemUTC(), client, new ObjectMapper(), deadlines, 2_000,
					new Capabilities(true, true));
			UUID key = UUID.randomUUID();
			var result = adapter.submit(new Command(key, UUID.randomUUID(), null, new Money(100, "USD"), "tok_card_wire", null));

			assertEquals(Outcome.UNKNOWN, result.outcome());
			assertEquals("TRANSPORT_FAILURE", result.reason());

			String expected = "idempotency-key: " + key;
			assertEquals(1, input.get(5, TimeUnit.SECONDS).lines().filter(line -> expected.equalsIgnoreCase(line)).count());
		}
	}

	private static String readHeaders(InputStream stream) throws java.io.IOException {
		var bytes = new java.io.ByteArrayOutputStream();
		while (bytes.size() < 8192) {
			int next = stream.read();
			if (next < 0) {
				break;
			}
			bytes.write(next);
			if (next == '\n' && bytes.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
				return bytes.toString(StandardCharsets.US_ASCII);
			}
		}
		throw new java.io.IOException("Client did not send HTTP headers");
	}
}
