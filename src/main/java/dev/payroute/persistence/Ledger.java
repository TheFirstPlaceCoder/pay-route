package dev.payroute.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import dev.payroute.domain.Lifecycle;
import dev.payroute.domain.Money;
import dev.payroute.domain.ProviderId;
import dev.payroute.persistence.StoreModels.Idempotency;
import dev.payroute.persistence.StoreModels.Job;
import dev.payroute.persistence.StoreModels.PaymentAttempt;
import dev.payroute.persistence.StoreModels.PaymentIntent;
import dev.payroute.persistence.StoreModels.Refund;
import dev.payroute.provider.PaymentProvider.Operation;

/** PostgreSQL storage for operations, provider attempts and fenced job ownership */
@Repository
@Profile("!simulator")
public class Ledger {
	private final JdbcTemplate jdbc;

	Ledger(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** Claims or reads the existing key in the caller's transaction */
	public Idempotency idempotency(String merchant, Operation operation, String key, String digest, UUID id) {
		jdbc.update("""
				INSERT INTO idempotency (merchant,operation,request_key,digest,resource_id)
				VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
				""", merchant, operation.name(), key, digest, id);

		return jdbc.queryForObject("""
				SELECT digest,resource_id FROM idempotency WHERE merchant=? AND operation=? AND request_key=?
				""", (rs, row) -> new Idempotency(rs.getString("digest"), uuid(rs, "resource_id")), merchant, operation.name(), key);
	}

	/** Creates a newly accepted payment in the caller's transaction */
	public void insertPayment(UUID id, String merchant, Money money, String token, String reference, ProviderId provider) {
		jdbc.update("""
				INSERT INTO payments (id,merchant,amount_minor,currency,method_token,merchant_reference,status,provider)
				VALUES (?,?,?,?,?,?,'CREATED',?)
				""", id, merchant, money.amountMinor(), money.currency(), token, reference, provider.value());
	}

	/** Reads a payment within the merchant's scope */
	public Optional<PaymentIntent> scopedPayment(UUID id, String merchant, boolean lock) {
		String sql = "SELECT * FROM payments WHERE id=? AND merchant=?" + (lock ? " FOR UPDATE" : "");
		return jdbc.query(sql, Ledger::paymentRow, id, merchant).stream().findFirst();
	}

	/** Reads the payment assigned to an internal job */
	public PaymentIntent payment(UUID id) {
		return jdbc.queryForObject("SELECT * FROM payments WHERE id=?", Ledger::paymentRow, id);
	}

	/** Updates status while guarding the expected previous state */
	public void paymentState(PaymentIntent old, Lifecycle.Payment next, ProviderId provider, String reference) {
		if (!Lifecycle.allows(old.status(), next)) {
			throw new IllegalStateException("Illegal payment transition");
		}

		int changed = jdbc.update("""
				UPDATE payments SET status=?,provider=?,provider_reference=?,captured_minor=?,updated_at=clock_timestamp()
				WHERE id=? AND status=?
				""", next.name(), provider.value(), reference, reference == null ? 0 : old.money().amountMinor(),
				old.id(), old.status().name());
		requireOne(changed);
	}

	/** Updates the selected provider after the prior attempt has been sealed */
	public void selectFallback(UUID paymentId, ProviderId provider) {
		requireOne(jdbc.update("""
				UPDATE payments SET provider=?,updated_at=clock_timestamp() WHERE id=? AND status='PROCESSING'
				""", provider.value(), paymentId));
	}

	/** Creates a refund reservation and its primary record. The caller holds the payment row lock */
	public void insertRefund(UUID id, PaymentIntent payment, Money money) {
		jdbc.update("""
				INSERT INTO refunds (id,payment_id,merchant,amount_minor,currency,provider,status)
				VALUES (?,?,?,?,?,?,'PENDING')
				""", id, payment.id(), payment.merchant(), money.amountMinor(), money.currency(), payment.provider().value());

		requireOne(jdbc.update("""
				UPDATE payments SET reserved_minor=reserved_minor+?,updated_at=clock_timestamp()
				WHERE id=? AND captured_minor-refunded_minor-reserved_minor>=?
				""", money.amountMinor(), payment.id(), money.amountMinor()));
	}

	/** Reads a refund within the merchant's scope */
	public Optional<Refund> scopedRefund(UUID id, String merchant) {
		return jdbc.query("SELECT * FROM refunds WHERE id=? AND merchant=?", Ledger::refundRow, id, merchant)
				.stream().findFirst();
	}

	/** Reads a refund assigned to an internal job */
	public Refund refund(UUID id) {
		return jdbc.queryForObject("SELECT * FROM refunds WHERE id=?", Ledger::refundRow, id);
	}

	/** Transitions a refund and atomically consumes or releases any terminal reservation */
	public void refundState(Refund old, Lifecycle.Refund next, String reference) {
		if (!Lifecycle.allows(old.status(), next)) {
			throw new IllegalStateException("Illegal refund transition");
		}

		requireOne(jdbc.update("""
				UPDATE refunds SET status=?,provider_reference=?,updated_at=clock_timestamp() WHERE id=? AND status=?
				""", next.name(), reference, old.id(), old.status().name()));

		if (next == Lifecycle.Refund.SUCCEEDED || next == Lifecycle.Refund.FAILED) {
			long amount = old.money().amountMinor();
			requireOne(jdbc.update("""
					UPDATE payments SET reserved_minor=reserved_minor-?,refunded_minor=refunded_minor+?,updated_at=clock_timestamp()
					WHERE id=? AND reserved_minor>=?
					""", amount, next == Lifecycle.Refund.SUCCEEDED ? amount : 0, old.paymentId(), amount));
		}
	}

	/** Adds durable work in the same transaction as its resource and first attempt */
	public UUID insertJob(UUID paymentId, UUID refundId) {
		UUID jobId = UUID.randomUUID();
		jdbc.update("INSERT INTO jobs (id,payment_id,refund_id) VALUES (?,?,?)", jobId, paymentId, refundId);
		return jobId;
	}

	/** Claims one due job with a bounded lease and a new fence */
	public Optional<Job> claim(long leaseMs) {
		return jdbc.query("""
				WITH due AS (
				    SELECT id FROM jobs WHERE NOT done AND NOT paused AND not_before<=clock_timestamp()
				        AND (lease_until IS NULL OR lease_until<=clock_timestamp())
				    ORDER BY not_before,id LIMIT 1 FOR UPDATE SKIP LOCKED
				)
				UPDATE jobs SET fence=fence+1,lease_until=clock_timestamp()+?*interval '1 millisecond'
				FROM due WHERE jobs.id=due.id RETURNING jobs.*
				""", Ledger::jobRow, leaseMs).stream().findFirst();
	}

	/** Locks the job only if the worker still owns its active lease */
	public Optional<Job> lockOwned(Job claim) {
		return jdbc.query("""
				SELECT * FROM jobs WHERE id=? AND fence=? AND NOT done AND NOT paused AND lease_until>clock_timestamp()
				FOR UPDATE
				""", Ledger::jobRow, claim.id(), claim.fence()).stream().findFirst();
	}

	/** Serializes an authenticated webhook with the current worker for the same operation */
	public Optional<Job> lockByAttempt(UUID attemptId, ProviderId provider) {
		return jdbc.query("""
				SELECT j.* FROM jobs j JOIN attempts a ON a.job_id=j.id
				WHERE a.id=? AND a.provider=? FOR UPDATE OF j
				""", Ledger::jobRow, attemptId, provider.value()).stream().findFirst();
	}

	/** Releases the lease and schedules, pauses or completes a locked job */
	public void settleJob(Job job, long delayMs, boolean pause, boolean done) {
		requireOne(jdbc.update("""
				UPDATE jobs SET lease_until=NULL,fence=fence+1,not_before=clock_timestamp()+?*interval '1 millisecond',
				    paused=?,done=? WHERE id=? AND fence=?
				""", delayMs, pause, done, job.id(), job.fence()));
	}

	/** Schedules an immediate recheck if the current disputed job has no active owner */
	public boolean recheck(Job job, UUID attemptId) {
		int changed = jdbc.update("""
				UPDATE jobs SET paused=false,not_before=clock_timestamp(),lease_until=NULL,fence=fence+1
				WHERE id=? AND NOT done AND (lease_until IS NULL OR lease_until<=clock_timestamp())
				    AND EXISTS(SELECT 1 FROM attempts WHERE id=? AND state='UNKNOWN')
				""", job.id(), attemptId);

		if (changed == 1) {
			jdbc.update("UPDATE attempts SET checks=0 WHERE id=?", attemptId);
		}

		return changed == 1;
	}

	/** Creates a new provider key before any network request can be sent */
	public PaymentAttempt insertAttempt(UUID jobId, ProviderId provider, int ordinal) {
		return jdbc.queryForObject("""
				INSERT INTO attempts (id,job_id,provider,ordinal,state) VALUES (?,?,?,?,'READY') RETURNING *
				""", Ledger::attemptRow, UUID.randomUUID(), jobId, provider.value(), ordinal);
	}

	/** Reads the most recent attempt within a locked job */
	public PaymentAttempt currentAttempt(UUID jobId) {
		return jdbc.queryForObject("SELECT * FROM attempts WHERE job_id=? ORDER BY ordinal DESC LIMIT 1",
				Ledger::attemptRow, jobId);
	}

	/** Reads ordered charge attempts for a merchant-scoped payment */
	public List<PaymentAttempt> chargeAttempts(UUID paymentId) {
		return jdbc.query("""
				SELECT a.* FROM attempts a JOIN jobs j ON j.id=a.job_id
				WHERE j.payment_id=? AND j.refund_id IS NULL ORDER BY a.ordinal
				""", Ledger::attemptRow, paymentId);
	}

	/** Updates only the expected attempt state in the current locked job */
	public void attemptState(PaymentAttempt old, Lifecycle.Attempt state, String reason, int checks, String reference) {
		requireOne(jdbc.update("""
				UPDATE attempts SET state=?,reason=?,checks=?,provider_reference=?,updated_at=clock_timestamp()
				WHERE id=? AND state=?
				""", state.name(), reason, checks, reference, old.id(), old.state().name()));
	}

	static UUID uuid(ResultSet rs, String field) throws SQLException {
		return rs.getObject(field, UUID.class);
	}

	static Instant instant(ResultSet rs, String field) throws SQLException {
		var value = rs.getObject(field, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}

	private static Money money(ResultSet rs) throws SQLException {
		return new Money(rs.getLong("amount_minor"), rs.getString("currency"));
	}

	private static PaymentIntent paymentRow(ResultSet rs, int row) throws SQLException {
		return new PaymentIntent(uuid(rs, "id"), rs.getString("merchant"), money(rs), rs.getString("method_token"),
				rs.getString("merchant_reference"), Lifecycle.Payment.valueOf(rs.getString("status")),
				ProviderId.parse(rs.getString("provider")), rs.getString("provider_reference"),
				rs.getLong("captured_minor"), rs.getLong("refunded_minor"), rs.getLong("reserved_minor"),
				instant(rs, "created_at"), instant(rs, "updated_at"));
	}

	private static Refund refundRow(ResultSet rs, int row) throws SQLException {
		return new Refund(uuid(rs, "id"), uuid(rs, "payment_id"), rs.getString("merchant"), money(rs),
				ProviderId.parse(rs.getString("provider")), rs.getString("provider_reference"),
				Lifecycle.Refund.valueOf(rs.getString("status")), instant(rs, "created_at"), instant(rs, "updated_at"));
	}

	private static Job jobRow(ResultSet rs, int row) throws SQLException {
		return new Job(uuid(rs, "id"), uuid(rs, "payment_id"), uuid(rs, "refund_id"), rs.getLong("fence"),
				rs.getBoolean("paused"), rs.getBoolean("done"));
	}

	private static PaymentAttempt attemptRow(ResultSet rs, int row) throws SQLException {
		return new PaymentAttempt(uuid(rs, "id"), uuid(rs, "job_id"), ProviderId.parse(rs.getString("provider")),
				rs.getInt("ordinal"), Lifecycle.Attempt.valueOf(rs.getString("state")), rs.getString("reason"),
				rs.getInt("checks"), rs.getString("provider_reference"), instant(rs, "created_at"), instant(rs, "updated_at"));
	}

	private static void requireOne(int changed) {
		if (changed != 1) {
			throw new IllegalStateException("Expected one guarded ledger update");
		}
	}
}
