package dev.payroute.application;

/** Application error with a stable API classification and a safe detail message */
public final class Rejected extends RuntimeException {
	/** Error classifications exposed by the API */
	public enum Kind { INVALID, CONFLICT, NOT_FOUND, NOT_ELIGIBLE, UNAUTHENTICATED, CONTENT_TOO_LARGE, DEPENDENCY }

	private final Kind kind;

	/**
	 * Creates a classified rejection
	 *
	 * @param kind API classification
	 * @param detail redacted explanation
	 */
	public Rejected(Kind kind, String detail) {
		super(detail);
		this.kind = kind;
	}

	/**
	 * Returns the API classification
	 *
	 * @return rejection category
	 */
	public Kind kind() {
		return kind;
	}
}
