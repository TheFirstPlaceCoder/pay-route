package dev.payroute.simulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import dev.payroute.domain.ProviderId;
import dev.payroute.provider.PaymentProvider.Command;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Operation;
import dev.payroute.provider.PaymentProvider.Outcome;
import dev.payroute.provider.ProviderProtocol;

@Component
@Profile("simulator")
final class SimulatorLedger {
	record Entry(Command command, Evidence evidence) {}

	private static final TypeReference<Map<UUID, Entry>> ENTRIES = new TypeReference<>() {};

	private final ProviderProtocol protocol;
	private final Path file;
	private final ObjectMapper json;
	private Map<UUID, Entry> entries;

	SimulatorLedger(@Value("${simulator.provider}") String provider, @Value("${simulator.data-file}") String file,
			ObjectMapper json) throws IOException {
		this.protocol = ProviderProtocol.of(ProviderId.parse(provider));
		this.file = Path.of(file).toAbsolutePath();
		this.json = json;
		Files.createDirectories(this.file.getParent());
		this.entries = Files.exists(this.file) ? Map.copyOf(json.readValue(this.file.toFile(), ENTRIES)) : Map.of();
	}

	ProviderProtocol protocol() {
		return protocol;
	}

	synchronized Optional<Evidence> lookup(UUID id) {
		return Optional.ofNullable(entries.get(id)).map(Entry::evidence);
	}

	synchronized List<Evidence> statement() {
		return entries.values().stream().map(Entry::evidence).toList();
	}

	synchronized Evidence submit(Command command, FaultMode mode) throws IOException {
		var existing = entries.get(command.requestId());
		if (existing != null) {
			if (!existing.command().equals(command)) {
				throw new IllegalArgumentException("Provider idempotency conflict");
			}
			return existing.evidence();
		}

		Outcome outcome = switch (mode) {
			case DECLINE -> Outcome.DECLINED;
			case SAFE_UNAVAILABLE -> Outcome.NOT_PROCESSED;
			default -> command.operation() == Operation.REFUND && !canRefund(command) ? Outcome.DECLINED : Outcome.SUCCESS;
		};
		String reference = outcome == Outcome.SUCCESS ? protocol.provider().value() + "-" + command.requestId() : null;
		var evidence = new Evidence(outcome, command.operation(), command.requestId(), command.money(), reference,
				command.captureReference(), outcome.name());

		var updated = new HashMap<>(entries);
		updated.put(command.requestId(), new Entry(command, evidence));
		persist(updated);
		entries = Map.copyOf(updated);
		return evidence;
	}

	private boolean canRefund(Command command) {
		var capture = entries.values().stream().filter(entry -> entry.evidence().outcome() == Outcome.SUCCESS
				&& entry.command().operation() == Operation.CHARGE && entry.evidence().reference().equals(command.captureReference())
				&& entry.command().paymentId().equals(command.paymentId())
				&& entry.command().money().currency().equals(command.money().currency())).findFirst();
		if (capture.isEmpty()) {
			return false;
		}

		long already = entries.values().stream().filter(entry -> entry.evidence().outcome() == Outcome.SUCCESS
				&& command.captureReference().equals(entry.evidence().captureReference()))
				.mapToLong(entry -> entry.command().money().amountMinor()).sum();

		return command.money().amountMinor() <= capture.get().command().money().amountMinor() - already;
	}

	private void persist(Map<UUID, Entry> updated) throws IOException {
		var tmp = Files.createTempFile(file.getParent(), "ledger-", ".tmp");
		try {
			try (var channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
				var bytes = ByteBuffer.wrap(json.writeValueAsBytes(updated));
				while (bytes.hasRemaining()) {
					channel.write(bytes);
				}
				channel.force(true);
			}
			Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(tmp);
		}
	}
}
