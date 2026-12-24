package dev.payroute.persistence;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import dev.payroute.persistence.StoreModels.OutboxEvent;

/** Stores transaction-bound domain events and idempotent consumer receipts */
@Repository
@Profile("!simulator")
public class EventStore {
	private final JdbcTemplate jdbc;
	private final JsonCodec json;

	EventStore(JdbcTemplate jdbc, JsonCodec json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	/** Appends an event in the caller's transaction */
	public void append(UUID aggregate, UUID paymentId, UUID attemptId, String eventType, String status) {
		UUID id = UUID.randomUUID();
		var payload = json.write(Map.of("id", id, "aggregateId", aggregate, "paymentId", paymentId,
				"attemptId", attemptId, "type", eventType, "status", status));

		jdbc.update("INSERT INTO outbox_events (id,aggregate_id,event_type,payload) VALUES (?,?,?,?::jsonb)",
				id, aggregate, eventType, payload);
	}

	/** Claims one unpublished event with a fresh lease and fence */
	public Optional<OutboxEvent> claim(long leaseMs) {
		return jdbc.query("""
				WITH due AS (
				    SELECT id FROM outbox_events WHERE published_at IS NULL AND not_before<=clock_timestamp()
				        AND (lease_until IS NULL OR lease_until<=clock_timestamp())
				    ORDER BY created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
				)
				UPDATE outbox_events SET fence=fence+1,lease_until=clock_timestamp()+?*interval '1 millisecond'
				FROM due WHERE outbox_events.id=due.id RETURNING outbox_events.*
				""", (rs, row) -> new OutboxEvent(Ledger.uuid(rs, "id"), Ledger.uuid(rs, "aggregate_id"),
				rs.getString("event_type"), rs.getString("payload"), rs.getLong("fence")), leaseMs).stream().findFirst();
	}

	/** Marks a durably acknowledged send if the publisher still owns its fence */
	public void acknowledged(OutboxEvent event) {
		jdbc.update("""
				UPDATE outbox_events SET published_at=clock_timestamp(),lease_until=NULL
				WHERE id=? AND fence=? AND lease_until>clock_timestamp()
				""", event.id(), event.fence());
	}

	/** Makes a failed event eligible for another delivery attempt */
	public void retry(OutboxEvent event, long delayMs) {
		jdbc.update("""
				UPDATE outbox_events SET not_before=clock_timestamp()+?*interval '1 millisecond',lease_until=NULL
				WHERE id=? AND fence=? AND published_at IS NULL
				""", delayMs, event.id(), event.fence());
	}

	/** Stores one consumer receipt regardless of Kafka delivery count */
	public boolean consume(UUID id, String payload) {
		return jdbc.update("INSERT INTO consumed_events (id,payload) VALUES (?,?::jsonb) ON CONFLICT DO NOTHING", id, payload) == 1;
	}
}
