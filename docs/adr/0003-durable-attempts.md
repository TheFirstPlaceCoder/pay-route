# 0003. Durable attempts

Accepted for 0.1.0.

A synchronous provider call while holding a database transaction would couple network latency to connection ownership and still leave an ambiguity if the process dies before commit. Intake commits the operation, job, provider key, audit and outbox. The worker commits the job claim and SENT state before leaving its transaction to call the provider.

A restarted worker obtains a greater fence and first checks the same key. Applying a result requires the active fence and the locked job. A signed webhook serializes through that same job row. A duplicate worker may perform a lookup or repeat the same remote key within the provider's contract. The simulator's durable key records absorb overlapping writes.
