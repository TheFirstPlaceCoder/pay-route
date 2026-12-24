package dev.payroute.application;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import dev.payroute.domain.ProviderId;
import dev.payroute.persistence.EvidenceStore;
import dev.payroute.persistence.EvidenceStore.Expected;
import dev.payroute.persistence.StoreModels.ReconciliationCase;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Outcome;

/** Compares read-only provider statements with the orchestrator ledger */
@Service
@Profile("!simulator")
public class Reconciliation {
	/** Statement comparison classification */
	public enum Finding { RESOLVED, UNKNOWN, MISSING_REMOTE, UNMATCHED_REMOTE, DUPLICATE, MISMATCH }

	/** One provider-specific reconciliation row with redacted identifiers */
	public record Line(UUID attemptId, Finding finding, String reason) {}

	/** Provider read-only comparison, sorted by request ID */
	public record Report(ProviderId provider, List<Line> entries) {}

	private final EvidenceStore store;
	private final ProviderRegistry providers;

	Reconciliation(EvidenceStore store, ProviderRegistry providers) {
		this.store = store;
		this.providers = providers;
	}

	/** Lists recent disputed attempts and whether each was resolved */
	public List<ReconciliationCase> cases() {
		return store.cases();
	}

	/** Lists unresolved attempts and their current recheck schedule */
	public List<EvidenceStore.Pending> pending() {
		return store.pending();
	}

	/** Compares current local records and a synthetic statement without initiating money movement */
	public Report report(ProviderId provider) {
		List<Evidence> statement;
		try {
			statement = providers.adapter(provider).statement();
		} catch (IllegalStateException ex) {
			throw new Rejected(Rejected.Kind.DEPENDENCY, "Provider statement is unavailable");
		}

		var remote = new HashMap<UUID, List<Evidence>>();
		var references = new HashMap<String, Integer>();
		for (Evidence item : statement) {
			remote.computeIfAbsent(item.requestId(), id -> new ArrayList<>()).add(item);
			if (item.reference() != null) {
				references.merge(referenceKey(item), 1, Integer::sum);
			}
		}

		var report = new ArrayList<Line>();
		for (Expected local : store.expected(provider)) {
			report.add(compare(local, remote.remove(local.attemptId()), references));
		}
		remote.forEach((id, items) -> {
			boolean duplicate = items.size() > 1 || hasSharedReference(items.getFirst(), references);
			report.add(new Line(id, duplicate ? Finding.DUPLICATE : Finding.UNMATCHED_REMOTE,
					duplicate ? "DUPLICATE_PROVIDER_ENTRY" : "LOCAL_ATTEMPT_NOT_FOUND"));
		});
		report.sort(java.util.Comparator.comparing(Line::attemptId));

		return new Report(provider, List.copyOf(report));
	}

	private static Line compare(Expected local, List<Evidence> remote, Map<String, Integer> refs) {
		UUID id = local.attemptId();
		if (remote == null) {
			return local.state().unsettled() ? new Line(id, Finding.UNKNOWN, "UNSETTLED_WITHOUT_ENTRY")
					: new Line(id, Finding.MISSING_REMOTE, "LOCAL_TERMINAL_ENTRY_NOT_FOUND");
		}

		Evidence item = remote.getFirst();
		if (remote.size() > 1 || hasSharedReference(item, refs)) {
			return new Line(id, Finding.DUPLICATE, "DUPLICATE_PROVIDER_ENTRY");
		}
		if (!item.outcome().terminal()) {
			return new Line(id, Finding.UNKNOWN, "REMOTE_UNSETTLED");
		}
		if (!local.money().equals(item.money()) || local.operation() != item.operation()
				|| !Objects.equals(local.captureReference(), item.captureReference())) {
			return new Line(id, Finding.MISMATCH, "AMOUNT_CURRENCY_OR_OPERATION");
		}

		if (local.state().unsettled()) {
			return new Line(id, Finding.UNKNOWN, "LOCAL_ATTEMPT_UNSETTLED");
		}
		var expected = switch (local.state()) {
			case SUCCEEDED -> Outcome.SUCCESS;
			case DECLINED -> Outcome.DECLINED;
			case NOT_PROCESSED -> Outcome.NOT_PROCESSED;
			default -> null;
		};

		return item.outcome() == expected && Objects.equals(local.reference(), item.reference())
				? new Line(id, Finding.RESOLVED, "MATCH") : new Line(id, Finding.MISMATCH, "OUTCOME_OR_REFERENCE");
	}

	private static boolean hasSharedReference(Evidence item, Map<String, Integer> refs) {
		return item.reference() != null && refs.get(referenceKey(item)) > 1;
	}

	private static String referenceKey(Evidence item) {
		return item.operation().name() + ":" + item.reference();
	}
}
