# Interview guide

## How to describe this project (say this first)

> **"A security-hardened offline payment prototype demonstrating the core distributed-systems, security, consistency and
> deferred-settlement challenges involved in offline payments."**

It is **not** NPCI/UPI infrastructure, it does not connect to a bank, and real offline UPI (UPI Lite) works differently.
Saying this yourself, before you are asked, is the strongest thing you can do. What *is* real engineering here: the
idempotency and double-spend protection, the replay protection, the transactional outbox, the failure handling, and the
fact that most of it is proven by concurrency tests against a real PostgreSQL.

**The story in 30 seconds.** A phone with no internet signs and encrypts a payment and gives it to nearby phones; one of
them eventually gets online and uploads it. The server must therefore cope with the same payment arriving many times,
arbitrarily late, through strangers. Money state lives in PostgreSQL and is protected by database constraints and row locks;
Redis shares rate limits across instances; settled payments are announced through Kafka using a transactional outbox so a
broker outage can never lose or fail a payment.

---

## The 22 questions

### 1. Why PostgreSQL?
Payments need ACID transactions, row-level locking and constraints that enforce invariants in the database itself
(`CHECK (balance >= 0)`, `UNIQUE` idempotency keys, foreign keys). I don't trust application code alone with money.
PostgreSQL is the **single source of truth**; everything else (Redis, Kafka) is derived or disposable. H2 stays for fast
local/dev tests, but the same ledger contract test runs on both, and it found a PostgreSQL-only deadlock H2 hid.

### 2. Why Redis?
For state that is **shared across instances, disposable and latency-sensitive**: rate-limit counters and lockout state.
An in-memory limiter allows N times the limit with N instances. Redis keeps one counter; each decision is one atomic Lua call;
every key has a TTL so it cannot grow unbounded. It is *not* used for anything whose loss would matter.

### 3. Why Kafka?
To tell *other* systems (notifications, analytics, fraud) that a payment was settled or rejected without coupling them to the
payment path. They can be slow, down or added later; Kafka buffers and lets new consumers replay history.
It is deliberately **not** in the settlement path.

### 4. Why a transactional outbox?
The **dual-write problem**: the DB and Kafka can't share a transaction. Write-DB-then-publish can lose the event if the
process dies in between; publish-then-write can announce a payment that never happened; publishing inside the transaction makes
payments fail when Kafka is down. The outbox writes the event **in the same DB transaction** as the payment, and a relay publishes
it afterwards. The event is exactly as durable as the payment. (`JpaOutboxWriter` uses `Propagation.MANDATORY`, so it cannot be
written outside a transaction.)

### 5. Why not put balances in Redis?
Redis is not a system of record: persistence is optional and asynchronous, there are no multi-key ACID transactions with
constraints, and an eviction or restart would silently change money. A rate-limit counter can be wrong for a minute without harm; a
balance cannot. So balances, payments, idempotency keys and nonces stay in PostgreSQL.

### 6. Idempotency vs concurrency control
*Idempotency*: "have I already done **this exact** request?" Ten identical requests must change state once. *Concurrency control*:
"can **two different** requests running together corrupt shared state?" Two different ₹800 payments from ₹1000 must not both
succeed. Different mechanisms: `UNIQUE(packet_hash)` / `UNIQUE(sender, nonce)` for the first; row locks + atomic conditional debit +
`CHECK` for the second. You need both.

### 7. Optimistic vs pessimistic locking
Optimistic: don't lock, detect a conflicting update at write time via a version column and retry. Good when conflicts are rare.
Pessimistic: lock the rows up front (`SELECT ... FOR UPDATE`). Good when contention is expected. Hot accounts are exactly that, and a
retry loop on a financial write adds complexity, so settlement is **pessimistic**; `@Version` remains as a safety net (a test shows a
stale write is rejected).

### 8. Why transactions?
Debit, credit, status change, audit rows and the outbox event are one logical operation. A transaction makes them all-or-nothing: if
anything fails, none of it happened, so there is no half-applied transfer and no "claimed" state to clean up. It is also what makes
retries safe.

### 9. How are negative balances prevented?
Three layers: the debit is a single statement `UPDATE ... SET balance = balance - :amt WHERE vpa = :v AND balance >= :amt` (0 rows =
insufficient funds); both accounts are row-locked first; and `CHECK (balance >= 0)` in the schema stops anything that slips past.
I mutation-tested it: removing the `WHERE balance >= :amt` makes the tests fail and the CHECK constraint is what stops the overdraft.

### 10. How are replay attacks prevented?
The signature covers sender, receiver, amount, **nonce and timestamp**, so none can be altered. The timestamp must be inside a
window; the nonce is permanently unique per sender (`UNIQUE(sender, nonce)`). An exact replay returns the original result and applies
nothing; the same nonce with different content is a `409` plus an audit event. Only authenticated requests consume a nonce, so an
attacker can't burn a victim's.

### 11. Encryption vs signing
Encryption hides data (reversible, needs a key). Signing proves who produced it and that it wasn't changed (anyone with the public key
verifies). Hashing is a one-way fingerprint. Here: AES-GCM + RSA-OAEP provide confidentiality; **Ed25519 provides authentication**.
Encryption alone proves nothing about the sender, since anyone can encrypt to a public key. That was the biggest hole in the original
prototype.

### 12. AES-GCM vs RSA-OAEP
AES-GCM is fast symmetric *authenticated* encryption: it encrypts the payload and detects tampering (the tag). RSA-OAEP is slow
asymmetric encryption suited to small data: it wraps the 32-byte AES key so the server (and only the server) can recover it. That
combination is *hybrid encryption*. A fresh AES key per packet means the GCM IV can never repeat under a key.

### 13. Why Ed25519?
Small keys and signatures (32/64 bytes), fast, deterministic (no per-signature randomness to get wrong), no parameter choices to
misconfigure, built into the JDK since 15. A good fit for a phone signing many small messages.

### 14. What happens if Redis goes down?
Nothing breaks. The Redis limiters throw, `Resilient*` decorators catch it and use an in-memory limiter instead, behind a circuit breaker
(skip Redis for 5 s after an error, then probe). Requests are neither failed nor unprotected, but limits become *per instance* (N times
looser). There's a metric and an alert (`upi_redis_fallbacks_total`). Client timeouts are 200 ms so a stalled Redis can't stall payments.

### 15. What happens if Kafka goes down?
Payments are unaffected: Kafka isn't on their path. Events stay `PENDING` in the outbox; the relay pauses with exponential backoff and
**doesn't count an outage as a failed attempt**, so nothing is dead-lettered because of it. When Kafka returns, the backlog is published.
Alert on `upi_outbox_oldest_pending_seconds`.

### 16. What if the DB commit succeeds but Kafka fails?
That's precisely the case the outbox exists for: the event was written in the same commit, so it's already durable and will be published
later. There is no window in which the payment exists and the event doesn't.

### 17. How are duplicate Kafka messages handled?
Delivery is at-least-once (e.g. the relay crashes after Kafka acknowledged but before marking the row). The consumer is idempotent: in one
transaction it writes its side effect and a `processed_events (consumer, event_id)` row (primary key). A second delivery finds the marker
and does nothing; two concurrent copies collide on the primary key and one rolls back; a failure marks nothing, so it is retried.

### 18. How does it scale horizontally?
The app is stateless: add instances behind a load balancer. Correctness doesn't depend on which instance handles a request because the
arbiters are database constraints and row locks. Rate limits are shared through Redis. Several relays can run at once thanks to
`FOR UPDATE SKIP LOCKED`; Kafka consumers scale by partitions. The limits to be honest about: PostgreSQL is the write bottleneck (hot
accounts serialise on their row lock), and one account's payments are inherently sequential.

### 19. How are keys rotated?
Every packet carries a key id, bound into the AES-GCM tag. To rotate: put a new current key in Vault and move the old one to
`retired_keys`; instances pick it up within 5 minutes (no restart), new packets use the new key and in-flight ones still decrypt;
after the maximum packet age the old key is removed. A failing Vault keeps the previous keys. Runbook: `docs/KEY_MANAGEMENT.md`.

### 20. How would you monitor it?
Prometheus metrics from Actuator on an internal port: payments by outcome, rejection reasons, idempotency hits, replay conflicts,
rate-limit rejections, outbox pending/failed/lag, consumer duplicates/poison, key-refresh failures, API latency histograms, Hikari pool.
Alerts on outbox lag and dead letters, Redis fallback, signature-failure spikes, replay conflicts, settlement errors, 5xx rate. Logs are
structured with a request id and trace id; OpenTelemetry traces follow a payment through Kafka.

### 21. What happens during a database failure?
Payments can't be processed and return an error with no side effects; readiness goes DOWN so a load balancer stops routing; clients retry
safely. If the DB dies mid-transaction, PostgreSQL discards the uncommitted transaction, so a retry either finds the committed result or
processes the payment once. Redis, Kafka and the relay are irrelevant to correctness here. (No HA/failover is configured in this repo.)

### 22. What can't the prototype guarantee compared with real banking/UPI infrastructure?
It doesn't settle with a bank or NPCI, has no double-entry ledger, reconciliation, KYC/limits/fraud systems, regulated key custody (HSM),
real device attestation or key revocation, or multi-region durability. And the **offline design itself** has an unsolvable gap: the
receiver cannot verify the sender's funds, so an offline payment is an IOU until it reaches the server and a malicious sender can
double-spend offline (one of two packets will be `REJECTED`). Real offline UPI uses pre-funded, hardware-backed wallets for exactly this.

---

## 20 questions an interviewer is likely to ask about *this* implementation

1. Your ledger test found a PostgreSQL-only deadlock. What was it, why did H2 not show it, and how did you fix it?
2. Why do you lock the accounts *before* inserting the transaction row?
3. Walk me through what happens when 10 identical requests arrive simultaneously.
4. Why is the idempotency key the ciphertext hash *and* `(sender, nonce)`?
5. Why can't you use the outer `packetId` as an idempotency or replay key?
6. How does the outbox guarantee an event is never lost, and what does it *not* guarantee?
7. Why is `JpaOutboxWriter` `Propagation.MANDATORY`?
8. Why does an outage not increment an event's failed-attempt counter?
9. What does `FOR UPDATE SKIP LOCKED` do, and what happens to rows locked by a relay that crashes?
10. Where can a Kafka message be duplicated, and how is the consumer safe?
11. Why is the consumer's `processed_events` marker written in the same transaction as the notification?
12. What does your rate limiter do when Redis is down, and what is the security cost?
13. Why is the Redis Lua script atomic, and what stops a counter from living forever?
14. What did you decide *not* to put in Redis, and why?
15. Why does the signature exist if the payload is already encrypted with AES-GCM?
16. How would an attacker holding the public server key try to forge a payment, and what stops them?
17. Walk through rotating the server key without downtime. What happens to in-flight packets?
18. What happens at startup in production if Vault is unreachable? And later, at runtime?
19. How do you know your concurrency tests would catch a bug (what did you mutation-test)?
20. Which parts of this are *not* verified by tests you actually ran, and how would you close that gap?

*(Answer 20 honestly: the Spring-level, Docker and Kafka tests need Maven/Docker; CI runs them on every push. Having a clear,
truthful answer to this one is worth more than any feature.)*
