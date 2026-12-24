package dev.payroute.worker;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import dev.payroute.application.ProviderRegistry;
import dev.payroute.application.WorkTransactions;
import dev.payroute.persistence.StoreModels.Work;
import dev.payroute.provider.PaymentProvider.Evidence;
import dev.payroute.provider.PaymentProvider.Outcome;

/** Dispatches bounded work and reconciles uncertain provider outcomes */
@Component
@Profile("!simulator")
@ConditionalOnProperty(name = "payroute.worker-enabled", havingValue = "true", matchIfMissing = true)
class PaymentWorker {
	private static final Logger LOG = LoggerFactory.getLogger(PaymentWorker.class);
	private static final int CONCURRENCY = 8;

	private final Semaphore slots = new Semaphore(CONCURRENCY);
	private final WorkTransactions transactions;
	private final ProviderRegistry providers;
	private final ExecutorService paymentWorkers;

	PaymentWorker(WorkTransactions transactions, ProviderRegistry providers, ExecutorService paymentWorkers) {
		this.transactions = transactions;
		this.providers = providers;
		this.paymentWorkers = paymentWorkers;
	}

	@Scheduled(fixedDelayString = "${payroute.poll-ms:50}")
	void dispatch() {
		for (int index = 0; index < CONCURRENCY && slots.tryAcquire(); index++) {
			try {
				paymentWorkers.execute(this::runOne);
			} catch (RejectedExecutionException shutdown) {
				slots.release();
				return;
			}
		}
	}

	private void runOne() {
		try {
			transactions.prepare().ifPresent(work -> transactions.complete(work, call(work)));
		} catch (RuntimeException ex) {
			LOG.atError().addKeyValue("error_type", ex.getClass().getSimpleName()).log("Payment work failed; lease may be recovered");
		} finally {
			slots.release();
		}
	}

	private Evidence call(Work work) {
		var provider = work.attempt().provider();
		var command = work.command();

		if (work.firstSend()) {
			return providers.submit(provider, command);
		}

		var capabilities = providers.adapter(provider).capabilities();
		if (!capabilities.lookup()) {
			return Evidence.unknown("LOOKUP_UNSUPPORTED");
		}

		var evidence = providers.lookup(provider, command);
		if (evidence.outcome() == Outcome.ABSENT && capabilities.idempotentWrites()
				&& command.requestId().equals(evidence.requestId())) {
			return providers.submit(provider, command);
		}

		return evidence;
	}
}
