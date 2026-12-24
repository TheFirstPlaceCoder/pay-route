package dev.payroute.persistence;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import dev.payroute.domain.Lifecycle;
import dev.payroute.domain.Money;
import dev.payroute.domain.ProviderId;
import dev.payroute.persistence.StoreModels.ReconciliationCase;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Operation;

/** Stores authenticated event deduplication, provider references and reconciliation cases */
@Repository
@Profile("!simulator")
public class EvidenceStore {
	/** Local statement row containing expected operation and immutable money fields */
	public record Expected(UUID attemptId, Operation operation, Money money, String captureReference,
			String reference, Lifecycle.Attempt state) {}

	/** An unresolved job and the status of its next lookup */
	public record Pending(UUID attemptId, UUID paymentId, UUID refundId, ProviderId provider,
			String reason, int checks, boolean paused, java.time.Instant nextCheckAt) {}

	private final JdbcTemplate jdbc;

	EvidenceStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** Records a webhook in the transaction applying its evidence */
	public boolean insertWebhook(ProviderId provider, String eventId, UUID attemptId, String digest) {
		return jdbc.update("""
				INSERT INTO webhook_events (provider,event_id,attempt_id,digest) VALUES (?,?,?,?) ON CONFLICT DO NOTHING
				""", provider.value(), eventId, attemptId, digest) == 1;
	}

	/** Reads the fingerprint of a previously received authenticated event */
	public String webhookDigest(ProviderId provider, String eventId) {
		return jdbc.queryForObject("SELECT digest FROM webhook_events WHERE provider=? AND event_id=?",
				String.class, provider.value(), eventId);
	}

	/** Records the application outcome for a webhook */
	public void disposition(ProviderId provider, String eventId, String result) {
		jdbc.update("UPDATE webhook_events SET disposition=? WHERE provider=? AND event_id=?",
				result, provider.value(), eventId);
	}

	/** Binds a provider reference to exactly one request per operation */
	public boolean bind(ProviderId provider, Evidence evidence) {
		jdbc.update("""
				INSERT INTO provider_receipts (provider,operation,reference,attempt_id)
				VALUES (?,?,?,?) ON CONFLICT DO NOTHING
				""", provider.value(), evidence.operation().name(), evidence.reference(), evidence.requestId());

		UUID owner = jdbc.queryForObject("""
				SELECT attempt_id FROM provider_receipts WHERE provider=? AND operation=? AND reference=?
				""", UUID.class, provider.value(), evidence.operation().name(), evidence.reference());
		return evidence.requestId().equals(owner);
	}

	/** Creates or reopens an evidence dispute without overwriting its initial timestamp */
	public void openCase(UUID attemptId, String reason, String details) {
		jdbc.update("""
				INSERT INTO reconciliation_cases (attempt_id,reason,details) VALUES (?,?,?)
				ON CONFLICT (attempt_id,reason) DO UPDATE SET details=excluded.details,resolved_at=NULL
				""", attemptId, reason, details);
	}

	/** Resolves open cases once authoritative matching evidence has been applied */
	public void resolveCases(UUID attemptId) {
		jdbc.update("""
				UPDATE reconciliation_cases SET resolved_at=clock_timestamp() WHERE attempt_id=? AND resolved_at IS NULL
				""", attemptId);
	}

	/** Lists recent evidence disputes */
	public List<ReconciliationCase> cases() {
		return jdbc.query("""
				SELECT * FROM reconciliation_cases ORDER BY opened_at DESC,attempt_id LIMIT 250
				""", (rs, row) -> new ReconciliationCase(Ledger.uuid(rs, "attempt_id"), rs.getString("reason"),
				rs.getString("details"), Ledger.instant(rs, "opened_at"), Ledger.instant(rs, "resolved_at")));
	}

	/** Lists recent unresolved work with its retry state and resource identifiers */
	public List<Pending> pending() {
		return jdbc.query("""
				SELECT a.id,j.payment_id,j.refund_id,a.provider,a.reason,a.checks,j.paused,j.not_before
				FROM attempts a JOIN jobs j ON j.id=a.job_id
				WHERE a.state='UNKNOWN' AND NOT j.done ORDER BY a.updated_at DESC,a.id LIMIT 250
				""", (rs, row) -> new Pending(Ledger.uuid(rs, "id"), Ledger.uuid(rs, "payment_id"), Ledger.uuid(rs, "refund_id"),
				ProviderId.parse(rs.getString("provider")), rs.getString("reason"), rs.getInt("checks"), rs.getBoolean("paused"),
				Ledger.instant(rs, "not_before")));
	}

	/** Reads the local side of a provider statement comparison */
	public List<Expected> expected(ProviderId provider) {
		return jdbc.query("""
				SELECT a.id,a.state,a.provider_reference,r.id AS refund_id,
				    COALESCE(r.amount_minor,p.amount_minor) AS amount_minor,COALESCE(r.currency,p.currency) AS currency,
				    CASE WHEN r.id IS NOT NULL THEN p.provider_reference END AS capture
				FROM attempts a JOIN jobs j ON j.id=a.job_id JOIN payments p ON p.id=j.payment_id
				    LEFT JOIN refunds r ON r.id=j.refund_id
				WHERE a.provider=? ORDER BY a.id
				""", (rs, row) -> new Expected(Ledger.uuid(rs, "id"),
				Ledger.uuid(rs, "refund_id") == null ? Operation.CHARGE : Operation.REFUND,
				new Money(rs.getLong("amount_minor"), rs.getString("currency")), rs.getString("capture"),
				rs.getString("provider_reference"), Lifecycle.Attempt.valueOf(rs.getString("state"))), provider.value());
	}

	/** Finds the provider for an attempt without locking any row */
	public Optional<ProviderId> provider(UUID attemptId) {
		return jdbc.query("SELECT provider FROM attempts WHERE id=?",
				(rs, row) -> ProviderId.parse(rs.getString("provider")), attemptId).stream().findFirst();
	}
}
