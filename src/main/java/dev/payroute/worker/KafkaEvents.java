package dev.payroute.worker;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

import dev.payroute.persistence.EventStore;
import dev.payroute.persistence.StoreModels.OutboxEvent;

/** Publishes the transactional outbox and stores deduplicated audit receipts */
@Component
@Profile("!simulator")
class KafkaEvents {
	static final String TOPIC = "payroute.events.v1";
	private static final Logger LOG = LoggerFactory.getLogger(KafkaEvents.class);
	private static final long LEASE_MS = 15_000;

	private final EventStore events;
	private final KafkaTemplate<String, String> kafka;
	private final ObjectMapper json;
	private final MeterRegistry metrics;

	KafkaEvents(EventStore events, KafkaTemplate<String, String> kafka, ObjectMapper json, MeterRegistry metrics) {
		this.events = events;
		this.kafka = kafka;
		this.json = json;
		this.metrics = metrics;
	}

	@Bean
	NewTopic eventTopic() {
		return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
	}

	@Bean
	static ProducerListener<Object, Object> auditProducerListener() {
		return new ProducerListener<>() {};
	}

	@Bean
	DefaultErrorHandler kafkaRetry() {
		return new DefaultErrorHandler(new FixedBackOff(1_000, FixedBackOff.UNLIMITED_ATTEMPTS));
	}

	@Scheduled(fixedDelayString = "${payroute.outbox-poll-ms:150}")
	void publish() {
		for (int index = 0; index < 12; index++) {
			var claimed = events.claim(LEASE_MS);
			if (claimed.isEmpty() || !send(claimed.get())) {
				return;
			}
		}
	}

	@KafkaListener(topics = TOPIC, autoStartup = "${payroute.consumer-enabled:true}")
	void consume(String payload) throws JsonProcessingException {
		String id = json.readTree(payload).path("id").asText();
		boolean inserted = events.consume(UUID.fromString(id), payload);

		metrics.counter("payroute.kafka.audit", "disposition", inserted ? "recorded" : "duplicate").increment();
	}

	private boolean send(OutboxEvent event) {
		try {
			kafka.send(TOPIC, event.aggregateId().toString(), event.payload()).get(7, TimeUnit.SECONDS);
			events.acknowledged(event);
			return true;
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException | TimeoutException | org.springframework.kafka.KafkaException ex) {
			events.retry(event, 1_000 + java.util.concurrent.ThreadLocalRandom.current().nextLong(250));
			LOG.atWarn().addKeyValue("event_id", event.id()).addKeyValue("error_type", ex.getClass().getSimpleName())
					.log("Kafka delivery will retry");
			return false;
		}
	}
}
