# 0006. Transactional outbox

Accepted for 0.1.0.

Publishing a Kafka event inline with a PostgreSQL update leaves a gap between independent commits. A state transition and its outbox row commit together. A publisher uses an expiring lease and fence, sends by aggregate ID, and marks the row only after a broker acknowledgment.

A lost acknowledgment or process failure may lead to replay. Consumer receipts are keyed by event ID and have no role in driving provider calls or mutating money. Delivery is at least once and consumers must tolerate reordered events. The sandbox retains outbox rows for inspection.
