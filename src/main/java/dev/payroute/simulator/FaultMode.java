package dev.payroute.simulator;

/** Deterministic simulator response and recovery behavior */
enum FaultMode {
	HEALTHY, DECLINE, SAFE_UNAVAILABLE, BEFORE_TIMEOUT, AFTER_TIMEOUT, AFTER_DISCONNECT,
	AMBIGUOUS_5XX, MALFORMED, LOOKUP_UNAVAILABLE;

	boolean holdsLookup() {
		return this == AFTER_TIMEOUT || this == AFTER_DISCONNECT || this == LOOKUP_UNAVAILABLE;
	}
}
