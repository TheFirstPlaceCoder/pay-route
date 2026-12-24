# 0004. Webhook authentication and deduplication

Accepted for 0.1.0.

Signing parsed JSON would let parser differences affect what the signature actually authenticates. Authenticate exact body bytes prefixed by the canonical timestamp and a dot. Use the JDK HMAC-SHA256 and constant-time byte comparison. Keep one secret per provider and a bounded timestamp window. Require a small, strictly shaped event envelope before processing.

A unique provider and event ID pair records the disposition in the same transaction as any state transition. A digest detects an event ID reused for changed content. The API stores redacted evidence classifications. Secret rotation is an operational limitation of this single-secret sandbox.
