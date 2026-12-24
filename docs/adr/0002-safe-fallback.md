# 0002. Safe fallback

Accepted for 0.1.0.

A transport failure can occur after a provider books a charge. Trying the next provider after every timeout improves apparent availability and risks a second debit. PayRoute retries lookup with bounded backoff and jitter. Same-key submission is eligible after ABSENT only with a provider idempotency guarantee. ABSENT describes a point-in-time lookup and leaves late execution possible.

A provider seal on NOT_PROCESSED proves that this key cannot execute subsequently. This permits the next candidate captured by the original routing policy. Business declines end the charge. An unresolved attempt keeps UNKNOWN and requires evidence to move forward.
