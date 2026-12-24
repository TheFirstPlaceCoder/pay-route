package dev.payroute.application;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.payroute.domain.Lifecycle;
import dev.payroute.domain.ProviderId;
import dev.payroute.persistence.EventStore;
import dev.payroute.persistence.EvidenceStore;
import dev.payroute.persistence.Ledger;
import dev.payroute.persistence.RouteBook;
import dev.payroute.persistence.StoreModels.Job;
import dev.payroute.persistence.StoreModels.PaymentAttempt;
import dev.payroute.persistence.StoreModels.RoutingDecision;
import dev.payroute.persistence.StoreModels.Work;
import dev.payroute.provider.PaymentProvider.Command;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Outcome;
import dev.payroute.provider.PaymentProvider.Webhook;
import dev.payroute.provider.Signatures;

/** Transaction boundaries shared by work execution and authenticated webhook application */
@Service
@Profile("!simulator")
public class WorkTransactions {
	private static final Logger LOG = LoggerFactory.getLogger(WorkTransactions.class);
	private static final long MAX_BACKOFF_MS = 30_000;
	private static final long LOCAL_DEFERRAL_MS = 1_000;

	private final Ledger ledger;
	private final RouteBook routes;
	private final EvidenceStore records;
	private final EventStore events;
	private final GatewaySettings settings;

	WorkTransactions(Ledger ledger, RouteBook routes, EvidenceStore records, EventStore events, GatewaySettings settings) {
		this.ledger = ledger;
		this.routes = routes;
		this.records = records;
		this.events = events;
		this.settings = settings;
	}

	/** Claims work and commits its provider request key before returning to the caller */
	@Transactional
	public Optional<Work> prepare() {
		return ledger.claim(settings.leaseMs()).map(job -> {
			var attempt = ledger.currentAttempt(job.id());
			var command = command(job, attempt);
			boolean firstSend = attempt.state() == Lifecycle.Attempt.READY;

			if (firstSend) {
				ledger.attemptState(attempt, Lifecycle.Attempt.SENT, "SEND_PREPARED", attempt.checks(), null);
				if (job.refundId() == null) {
					var payment = ledger.payment(job.paymentId());
					if (payment.status() != Lifecycle.Payment.PROCESSING) {
						paymentState(job, attempt, Lifecycle.Payment.PROCESSING, null);
					}
				} else {
					refundState(job, attempt, Lifecycle.Refund.PROCESSING, null);
				}
			}

			return new Work(job, attempt, command, firstSend);
		});
	}

	/** Applies provider evidence if this worker still owns the current lease */
	@Transactional
	public boolean complete(Work work, Evidence evidence) {
		// Проверка fence под блокировкой не даёт опоздавшему воркеру перезаписать результат нового владельца
		var owned = ledger.lockOwned(work.job());
		if (owned.isEmpty()) {
			return false;
		}

		Job job = owned.get();
		var current = ledger.currentAttempt(job.id());
		apply(job, current, work.command(), evidence, true);

		return true;
	}

	/** Deduplicates and applies already authenticated evidence in a single transaction */
	@Transactional
	public String webhook(ProviderId provider, Webhook event, String digest) {
		var evidence = event.evidence();
		if (!records.insertWebhook(provider, event.eventId(), evidence.requestId(), digest)) {
			if (!Signatures.equal(records.webhookDigest(provider, event.eventId()), digest)) {
				throw new Rejected(Rejected.Kind.CONFLICT, "Webhook event ID was reused for different content");
			}
			return "DUPLICATE";
		}

		var match = ledger.lockByAttempt(evidence.requestId(), provider);
		String disposition = "UNMATCHED";
		if (match.isPresent()) {
			Job job = match.get();
			var current = ledger.currentAttempt(job.id());
			if (job.done() || !current.id().equals(evidence.requestId()) || current.state() == Lifecycle.Attempt.READY) {
				disposition = "STALE";
			} else if (!evidence.outcome().terminal()) {
				disposition = "UNSETTLED";
			} else {
				disposition = apply(job, current, command(job, current), evidence, false);
			}
		}

		records.disposition(provider, event.eventId(), disposition);
		return disposition;
	}

	/** Schedules a disputed attempt for evidence lookup without changing its status */
	@Transactional
	public void recheck(UUID attemptId) {
		var provider = records.provider(attemptId)
				.orElseThrow(() -> new Rejected(Rejected.Kind.NOT_FOUND, "Attempt not found"));
		var job = ledger.lockByAttempt(attemptId, provider).orElseThrow();

		if (!ledger.recheck(job, attemptId)) {
			throw new Rejected(Rejected.Kind.CONFLICT, "Attempt is active or already settled");
		}
	}

	private Command command(Job job, PaymentAttempt attempt) {
		var payment = ledger.payment(job.paymentId());
		if (job.refundId() == null) {
			return new Command(attempt.id(), job.paymentId(), null, payment.money(), payment.methodToken(), null);
		}

		var refund = ledger.refund(job.refundId());
		return new Command(attempt.id(), job.paymentId(), job.refundId(), refund.money(), null, payment.providerReference());
	}

	private String apply(Job job, PaymentAttempt attempt, Command command, Evidence evidence, boolean worker) {
		if (!attempt.state().unsettled()) {
			throw new IllegalStateException("Cannot settle a terminal attempt");
		}
		if (!evidence.outcome().terminal()) {
			unknown(job, attempt, evidence.reason(), evidence.outcome() == Outcome.DEFERRED);
			return "UNSETTLED";
		}
		if (!matches(command, evidence)
				|| evidence.outcome() == Outcome.SUCCESS && !records.bind(attempt.provider(), evidence)) {
			records.openCase(attempt.id(), "EVIDENCE_MISMATCH", "Provider evidence did not match the stored operation");
			if (worker) {
				unknown(job, attempt, "EVIDENCE_MISMATCH", false);
			}
			return "MISMATCH";
		}

		Lifecycle.Attempt result = switch (evidence.outcome()) {
			case SUCCESS -> Lifecycle.Attempt.SUCCEEDED;
			case DECLINED -> Lifecycle.Attempt.DECLINED;
			case NOT_PROCESSED -> Lifecycle.Attempt.NOT_PROCESSED;
			default -> throw new IllegalStateException("Expected settled provider evidence");
		};

		ledger.attemptState(attempt, result, evidence.reason(), attempt.checks(), evidence.reference());
		records.resolveCases(attempt.id());
		logOutcome(job, attempt, result);

		if (job.refundId() != null) {
			refundState(job, attempt, result == Lifecycle.Attempt.SUCCEEDED ? Lifecycle.Refund.SUCCEEDED : Lifecycle.Refund.FAILED,
					evidence.reference());
		} else {
			if (result == Lifecycle.Attempt.NOT_PROCESSED && fallback(job, attempt)) {
				return "FALLBACK_SCHEDULED";
			}
			var next = switch (result) {
				case SUCCEEDED -> Lifecycle.Payment.SUCCEEDED;
				case DECLINED -> Lifecycle.Payment.DECLINED;
				default -> Lifecycle.Payment.FAILED;
			};
			paymentState(job, attempt, next, evidence.reference());
		}

		ledger.settleJob(job, 0, false, true);
		return "APPLIED";
	}

	private boolean fallback(Job job, PaymentAttempt prior) {
		RoutingDecision choice = routes.decision(prior.id());
		if (prior.ordinal() >= choice.ranking().size()) {
			return false;
		}

		// Новый ключ допустим только после необратимого подтверждения, что прежний ключ уже не спишет деньги
		var provider = choice.ranking().get(prior.ordinal()).provider();
		var attempt = ledger.insertAttempt(job.id(), provider, prior.ordinal() + 1);
		routes.record(attempt, new RoutingDecision(choice.policyVersion(), choice.correlationId(), provider,
				choice.ranking(), "SEALED_PRIOR_ATTEMPT"));

		var payment = ledger.payment(job.paymentId());
		if (payment.status() == Lifecycle.Payment.UNKNOWN) {
			paymentState(job, attempt, Lifecycle.Payment.PROCESSING, null);
		} else {
			ledger.selectFallback(job.paymentId(), provider);
		}

		events.append(job.paymentId(), job.paymentId(), attempt.id(), "payment.fallback_scheduled", Lifecycle.Payment.PROCESSING.name());
		ledger.settleJob(job, 0, false, false);
		return true;
	}

	private void unknown(Job job, PaymentAttempt attempt, String reason, boolean deferred) {
		boolean alreadyUnknown = attempt.state() == Lifecycle.Attempt.UNKNOWN;
		int checks = attempt.checks() + (deferred ? 0 : 1);
		ledger.attemptState(attempt, Lifecycle.Attempt.UNKNOWN, reason, checks, null);

		if (!alreadyUnknown) {
			if (job.refundId() == null) {
				paymentState(job, attempt, Lifecycle.Payment.UNKNOWN, null);
			} else {
				refundState(job, attempt, Lifecycle.Refund.UNKNOWN, null);
			}
			logOutcome(job, attempt, Lifecycle.Attempt.UNKNOWN);
		}

		boolean pause = checks >= settings.maxLookups();
		if (pause) {
			records.openCase(attempt.id(), "RECOVERY_LIMIT", reason);
		}

		long delay = deferred ? LOCAL_DEFERRAL_MS : Math.min(MAX_BACKOFF_MS, settings.retryMs() * (1L << Math.min(10, checks - 1)));
		long jitter = ThreadLocalRandom.current().nextLong(delay / 4 + 1);
		ledger.settleJob(job, delay + jitter, pause, false);
	}

	private void paymentState(Job job, PaymentAttempt attempt, Lifecycle.Payment status, String reference) {
		var payment = ledger.payment(job.paymentId());
		ledger.paymentState(payment, status, attempt.provider(), reference);
		events.append(payment.id(), payment.id(), attempt.id(), "payment.state_changed", status.name());
	}

	private void refundState(Job job, PaymentAttempt attempt, Lifecycle.Refund status, String reference) {
		var refund = ledger.refund(job.refundId());
		ledger.refundState(refund, status, reference);
		events.append(refund.id(), job.paymentId(), attempt.id(), "refund.state_changed", status.name());
	}

	private static boolean matches(Command command, Evidence evidence) {
		return command.requestId().equals(evidence.requestId()) && command.operation() == evidence.operation()
				&& command.money().equals(evidence.money())
				&& java.util.Objects.equals(command.captureReference(), evidence.captureReference());
	}

	private static void logOutcome(Job job, PaymentAttempt attempt, Lifecycle.Attempt result) {
		LOG.atInfo().addKeyValue("payment_id", job.paymentId()).addKeyValue("refund_id", job.refundId())
				.addKeyValue("attempt_id", attempt.id()).addKeyValue("provider", attempt.provider().value())
				.addKeyValue("attempt_state", result).log("Provider attempt outcome");
	}
}
