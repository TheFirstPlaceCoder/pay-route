package dev.payroute.persistence;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import dev.payroute.domain.ProviderId;
import dev.payroute.domain.RoutingPolicy;
import dev.payroute.persistence.StoreModels.PaymentAttempt;
import dev.payroute.persistence.StoreModels.RoutingDecision;

/** Stores immutable policy snapshots and routing decisions */
@Repository
@Profile("!simulator")
public class RouteBook {
	private static final TypeReference<List<RoutingPolicy.Rule>> RULES = new TypeReference<>() {};
	private static final TypeReference<List<RoutingPolicy.Candidate>> RANKING = new TypeReference<>() {};

	private final JdbcTemplate jdbc;
	private final JsonCodec json;

	RouteBook(JdbcTemplate jdbc, JsonCodec json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	/** Reads the latest committed, immutable routing policy in a single statement */
	public RoutingPolicy current() {
		return jdbc.queryForObject("SELECT * FROM routing_policy ORDER BY version DESC LIMIT 1", (rs, row) ->
				new RoutingPolicy(rs.getLong("version"), RoutingPolicy.Strategy.valueOf(rs.getString("strategy")),
						json.read(rs.getString("rules"), RULES)));
	}

	/** Inserts a successor version and detects concurrent publishers via the primary key */
	public boolean publish(RoutingPolicy policy) {
		return jdbc.update("""
				INSERT INTO routing_policy (version,strategy,rules) VALUES (?,?,?::jsonb) ON CONFLICT DO NOTHING
				""", policy.version(), policy.strategy().name(), json.write(policy.rules())) == 1;
	}

	/** Records the exact ranking and policy version used by a charge attempt */
	public void record(PaymentAttempt attempt, RoutingDecision decision) {
		jdbc.update("""
				INSERT INTO routing_decisions (attempt_id,policy_version,correlation_id,ranking,chosen_provider,reason)
				VALUES (?,?,?,?::jsonb,?,?)
				""", attempt.id(), decision.policyVersion(), decision.correlationId(), json.write(decision.ranking()),
				decision.chosenProvider().value(), decision.reason());
	}

	/** Reads the immutable routing audit for a charge attempt */
	public RoutingDecision decision(UUID attemptId) {
		return jdbc.queryForObject("SELECT * FROM routing_decisions WHERE attempt_id=?", (rs, row) ->
				new RoutingDecision(rs.getLong("policy_version"), Ledger.uuid(rs, "correlation_id"),
						ProviderId.parse(rs.getString("chosen_provider")), json.read(rs.getString("ranking"), RANKING),
						rs.getString("reason")), attemptId);
	}
}
