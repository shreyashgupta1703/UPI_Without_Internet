# UPI Offline Mesh — Demo

> **What this is (and is not).** A security-hardened offline payment *prototype* that demonstrates the core distributed-systems, security, consistency and deferred-settlement challenges involved in offline payments. It is **not** NPCI/UPI infrastructure, it does not talk to any bank or payment network, and it must not be described as such.

A Spring Boot backend that demonstrates **offline UPI payments routed through a Bluetooth-style mesh network**. You're in a basement with zero connectivity. You send your friend ₹500. Your phone encrypts the payment, broadcasts it to nearby phones, and the packet hops device-to-device until *some* phone walks outside, gets 4G, and silently uploads it to this backend. The backend decrypts, deduplicates, and settles.

This repo is the **server side** of that system, plus a software simulator of the mesh so you can demo the whole flow on a single laptop without any real Bluetooth hardware.

---

## Table of Contents

1. [What this demo proves](#what-this-demo-proves)
2. [How to run it](#how-to-run-it)
3. [The demo flow (step by step)](#the-demo-flow-step-by-step)
4. [Configuration, profiles and secrets](#configuration-profiles-and-secrets)
5. [Architecture](#architecture)
6. [Why each technology exists](#why-each-technology-exists)
7. [Complete payment request flow](#complete-payment-request-flow)
8. [Security design](#security-design)
9. [Idempotency, concurrency and replay protection](#idempotency-concurrency-and-replay-protection)
10. [Database architecture](#database-architecture)
11. [Redis responsibilities](#redis-responsibilities)
12. [Kafka and the transactional outbox](#kafka-and-the-transactional-outbox)
13. [Observability](#observability)
14. [Key management](#key-management)
15. [Docker](#docker)
16. [CI/CD](#cicd)
17. [Testing strategy and verification status](#testing-strategy-and-verification-status)
18. [Failure scenarios](#failure-scenarios)
19. [API reference](#api-reference)
20. [Interview map and guide](#interview-map-and-guide)
21. [Production limitations](#production-limitations)
22. [Honest limitations of the concept](#honest-limitations-of-the-concept)

---

## What this demo proves

The system shows these things working end to end:

1. **A payment can travel from sender to backend through untrusted intermediaries** without any of them being able to read or tamper with it. (Hybrid RSA-OAEP + AES-256-GCM encryption.)
2. **Only the account holder's device can authorise a payment.** Every payment carries an Ed25519 signature that is verified against the sender's registered device key. Encrypting to the server's *public* key proves nothing about who sent a packet; the signature does.
3. **Even if the same payment reaches the backend simultaneously through many bridge nodes, or a client retries after a timeout, it settles exactly once.** The arbiter is a database UNIQUE constraint, not application memory.
4. **Concurrent payments cannot overspend an account.** Row locks, an atomic conditional debit and a `CHECK (balance >= 0)` constraint.
5. **Tampered, forged, stale and replayed packets are rejected** before they touch the ledger, and the attempt is recorded in an audit trail.

You'll see most of this in the dashboard; the rest is demonstrated by the tests.

---

## How to run it

### Prerequisites

- **JDK 17 or newer** installed and on PATH (or `JAVA_HOME` set). Check with `java -version`.
- That's it for local development. No database to install (an in-memory H2 is used by the default `dev` profile), no Redis, no Kafka, no Maven (the wrapper handles it). Just Java.
- Optional: **Docker** for the full PostgreSQL + Redis + Kafka stack (see [Docker](#docker)) and for the integration tests that use real infrastructure.

### Run on Windows

Open a terminal in the project folder and run:

```cmd
mvnw.cmd spring-boot:run
```

The first run downloads Maven (~10 MB) and all dependencies (~80 MB) — give it a couple of minutes. Subsequent runs start in a few seconds.

### Run on Mac/Linux

```bash
./mvnw spring-boot:run
```

### Open the dashboard

Once you see `Started UpiMeshApplication in X.XXX seconds`, open:

**http://localhost:8080**

You'll get a dark dashboard with everything you need to drive the demo.

### Stop the server

`Ctrl+C` in the terminal.

### Three ways to run it

| Mode | Command | What you get |
|---|---|---|
| **Local, no Docker** | `./mvnw spring-boot:run` | `dev` profile: in-memory H2, in-process rate limits, events off, demo dashboard |
| **Full stack, demo** | `docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build` | Dashboard on **real** PostgreSQL + Redis + Kafka (after `scripts/generate-env.sh`) |
| **Full stack, production-like** | `docker compose up -d --build` | `prod` profile: no demo accounts, admin token required, Vault/env keys, health probes |

### Run the tests

```bash
./mvnw test          # H2-based tests always run; PostgreSQL/Redis/Kafka tests use Docker (Testcontainers) or are skipped
```

See [Tests and verification status](#tests-and-verification-status) for what each test class proves.

---

## The demo flow (step by step)

The dashboard has four buttons that walk through the full pipeline. The intended sequence:

### Step 1 — Compose a payment

Choose sender, receiver and amount (the PIN field is kept for the UI but is ignored by the server: see Security design). Click **"📤 Inject into Mesh"**.

**What actually happens on the backend:**
- The server pretends to be the sender's phone.
- It builds a `PaymentInstruction` with a unique nonce (the payment id) and current timestamp.
- It **signs** it with the sender's simulated device key (Ed25519). On a real phone this key lives in the secure enclave / Android Keystore.
- It encrypts the signed instruction with the server's RSA public key (hybrid encryption — see below), tagged with the server key id.
- It wraps the ciphertext in a `MeshPacket` with a TTL of 5.
- It hands the packet to `phone-alice`, an offline virtual device.

You'll see `phone-alice` now holds 1 packet.

### Step 2 — Run gossip rounds

Click **"🔄 Run Gossip Round"**. Then click it again.

Each round, every device that holds a packet broadcasts it to every other device within "Bluetooth range" (which, in our simulator, means everyone). TTL decrements per hop.

After 1 round: every device holds the packet. After 2 rounds: still every device — TTL is just lower.

In the real system this would happen organically as people walk past each other in the basement.

### Step 3 — Bridge node walks outside

Click **"📡 Bridges Upload to Backend"**.

`phone-bridge` is the only device with `hasInternet=true`. The dashboard simulates that phone walking outside and getting 4G. It POSTs every packet it holds to `/api/bridge/ingest`.

The backend pipeline runs (details in [Transaction flow](#transaction-flow)):
1. Hash the ciphertext (`SHA-256`) and check whether that packet was already processed.
2. Decrypt (RSA-OAEP unwrap + AES-GCM tag check).
3. Verify the sender's **signature**.
4. Verify freshness (`signedAt` within the allowed window) and the payment-id (nonce) uniqueness.
5. Run lock → debit → credit → audit in a single DB transaction.

Watch the **Account Balances** table — money has moved. Watch the **Transaction Ledger** — a new row appears.

### Step 4 — Demonstrate idempotency (the killer feature)

Reset the mesh (this clears the simulated devices only: idempotency records are durable database rows and are deliberately kept). Inject a single packet. Run gossip 2 times. Now **all 5 devices hold the same packet**.

To see idempotency in action:

1. Click "Inject" once.
2. Click "Gossip" twice.
3. Click "Flush Bridges" — only `phone-bridge` is a bridge in the default seed, so just one upload happens.

To exercise the *concurrent duplicate* case properly, run the tests:
```bash
./mvnw test -Dtest=IdempotencyConcurrencyTest,PaymentIdempotencyTest
```

They fire several threads at `BridgeIngestionService.ingest()` simultaneously with the same packet (or with re-encrypted retries of the same payment) and verify that exactly one settles, the rest are reported as duplicates of the original transaction, and the sender is debited exactly once.

---


---


## Configuration, profiles and secrets

**Nothing secret is stored in the repository.** Secrets come from environment variables (see [`.env.example`](.env.example)); `.env`, `*.pem`, `*.key` etc. are git-ignored, and `SecretHygieneTest` fails the build if a key-like blob is committed. For Docker, `scripts/generate-env.sh` writes a `.env` with random secrets (mode 600, never overwrites).

### Profiles

| Profile | Selected with | Database | Redis / Kafka | Intended use |
|---|---|---|---|---|
| `dev` (default; no profile needed) | nothing | in-memory H2 (or any DB via `UPI_DB_*`) | off | local development, the demo dashboard |
| `test` | `@ActiveProfiles("test")` | in-memory H2 | off | automated tests |
| `prod` | `SPRING_PROFILES_ACTIVE=prod` | **PostgreSQL only** (`UPI_DB_URL/USER/PASSWORD` have **no defaults**) | on | production-like deployments |

`prod` forces `upi.security.environment=prod`, disables the demo, and the application **refuses to start** if a secret is missing, a database is H2, the admin token is weak, or demo mode is on (`SecuritySettings`, `KeyRing`). Error messages name the *variable*, never its value.

### Environment variables

| Variable | Purpose | Default |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `dev` / `test` / `prod` | `dev` |
| `UPI_DB_URL`, `UPI_DB_USER`, `UPI_DB_PASSWORD` | database | H2 in dev; **required** in prod |
| `UPI_DB_POOL_SIZE` | Hikari pool size | `10` |
| `UPI_ADMIN_TOKEN` | guards admin endpoints (`X-Admin-Token`) | empty (open in dev); **required, >= 32 chars** in prod |
| `UPI_DEMO_ENABLED` | demo accounts/simulator | `true` (dev); must be `false` in prod |
| `UPI_KEY_PROVIDER` | `env` or `vault` | `env` (dev), `vault` (prod profile) |
| `UPI_SERVER_KEY_ID`, `UPI_SERVER_PRIVATE_KEY`, `UPI_RETIRED_PRIVATE_KEYS` | server RSA key (base64 **PKCS#8**) when provider = `env` | ephemeral key in dev |
| `VAULT_ADDR`, `VAULT_TOKEN` or `VAULT_ROLE_ID`+`VAULT_SECRET_ID`, `VAULT_NAMESPACE`, `UPI_VAULT_KEY_PATH` | Vault provider | -- |
| `UPI_REDIS_ENABLED`, `UPI_REDIS_HOST`, `UPI_REDIS_PORT`, `UPI_REDIS_PASSWORD`, `UPI_REDIS_SSL` | Redis | off in dev; host/password **required** in prod |
| `UPI_EVENTS_ENABLED`, `UPI_EVENTS_CONSUMER_ENABLED`, `UPI_KAFKA_BOOTSTRAP_SERVERS`, `UPI_KAFKA_CREATE_TOPICS`, `UPI_KAFKA_REPLICAS` | outbox + Kafka | off in dev; on in prod (bootstrap servers **required**) |
| `UPI_MANAGEMENT_PORT` | Actuator port | `8081` |
| `UPI_TRACING_SAMPLING`, `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` | OpenTelemetry tracing | `0.0` (off) |

Generate secrets (note the `pkcs8` step: on OpenSSL 3.x `genpkey -outform DER` alone writes PKCS#1, which the app rejects with a message telling you how to fix it):

```bash
openssl rand -base64 48 | tr -d '\n/+='                                                            # UPI_ADMIN_TOKEN
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 | openssl pkcs8 -topk8 -nocrypt -outform DER | base64 | tr -d '\n'   # UPI_SERVER_PRIVATE_KEY
```

**Dashboard + admin token.** In dev with no `UPI_ADMIN_TOKEN` the dashboard works out of the box. If you set a token, the dashboard's own API calls need the `X-Admin-Token` header.

---

## Architecture

```
 sender phone (offline)             mesh (untrusted phones)                   backend (this repo)
┌────────────────────────┐        ┌──────────────────────┐        ┌──────────────────────────────────────────────┐
│ signed + encrypted     │ gossip │ can see only         │  4G    │ POST /api/bridge/ingest                      │
│ PaymentInstruction     │ ─────▶ │ ciphertext + keyId   │ ─────▶ │   rate limit ──(Redis, shared)               │
│ (Ed25519, RSA-OAEP,    │        │ cannot read or alter │ bridge │   authenticate + dedupe + validate           │
│  AES-256-GCM)          │        │ without detection    │        │   ONE PostgreSQL transaction:                │
└────────────────────────┘        └──────────────────────┘        │     lock accounts → insert tx → debit/credit │
                                                                  │     → audit rows → OUTBOX event              │
                                                                  └───────────────┬──────────────────────────────┘
                                                                                  │ commit (PostgreSQL = source of truth)
                                         ┌────────────────────────────────────────┴───────────────┐
                                         │ outbox relay (background, retries, SKIP LOCKED)        │
                                         └────────────────────────┬───────────────────────────────┘
                                                                  ▼
                                                        Kafka topic payments.events ──▶ consumer (idempotent) ──▶ notifications
                                                                  │ poison / repeated failure
                                                                  ▼
                                                        payments.events.DLT (dead letters)

 Cross-cutting: Actuator + Prometheus + OpenTelemetry · Flyway migrations · Vault/env key provider · request ids
```

| Package | Role |
|---|---|
| `core` | Pure Java, no Spring: `PaymentSigner` (Ed25519), `PaymentValidator`, `FreshnessPolicy`, `TransactionStateMachine`, `OpsMetrics`, `Masking`, `InputSanitizer` |
| `crypto` | `HybridCryptoService` (RSA-OAEP + AES-256-GCM), `KeyRing`, key sources (`EnvKeyMaterialSource`, `VaultKeyMaterialSource`), `RefreshableKeyProvider`, `ServerKeyHolder` |
| `ratelimit` | `RateLimiter`/`FailureTracker` interfaces; in-memory, Redis (Lua) and resilient (fallback + circuit breaker) implementations; `AbuseProtection` |
| `service` | `BridgeIngestionService` (the pipeline), `SettlementService` (the money path), `IdempotencyService`, `AuditService`, demo + mesh simulator |
| `events` | transactional outbox: `OutboxWriter`, `OutboxRelay` (pure logic), JPA store, Kafka sender/consumer, `PaymentEventHandler` (idempotent) |
| `observability` | Micrometer bridge, metric naming, outbox gauges |
| `api` | error handling (`ApiError`/`ErrorCode`), request-id filter, rate-limit and admin interceptors |
| `model` | JPA entities and repositories |
| `resources/db/migration` | Flyway `V1` baseline, `V2` integrity/idempotency/audit, `V3` outbox + consumer idempotency |

---

## Why each technology exists

Every component answers one concrete problem. If a component cannot be justified this way, it should not be in the system.

| Technology | The problem it solves here | What it deliberately does NOT do |
|---|---|---|
| **PostgreSQL** | The **authoritative, transactional** state: balances, payments, idempotency keys, audit trail, outbox. ACID transactions, row locks, `UNIQUE`/`CHECK`/`FOREIGN KEY` constraints enforce financial invariants in the database itself | -- |
| **Redis** | **Ephemeral, shared, low-latency** state: rate-limit counters and lockout state that all instances must see | Never holds balances, payments, idempotency or replay records. Losing it loses nothing that matters |
| **Kafka** | **Asynchronous** fan-out of "payment settled/rejected" events to other services (notifications, analytics) without coupling them to the payment path | Never on the critical settlement path. A broker outage cannot fail or roll back a payment |
| **Transactional outbox** | **Reliable** DB-to-Kafka publishing. Solves the *dual-write problem* (see below) | Does not give exactly-once delivery; it gives at-least-once, so consumers are idempotent |
| **Flyway** | **Versioned, repeatable schema changes**, tested on H2 and PostgreSQL, no manual DDL in production | -- |
| **Docker / Compose** | **Reproducible environment**: the same stack on a laptop and in CI | Not a deployment system |
| **Actuator + Prometheus** | **Metrics and health**: payment outcomes, idempotency hits, rate-limit rejections, outbox lag, JVM, pool, HTTP latency | Does not log or expose payment data |
| **OpenTelemetry** | **Distributed tracing** across the request, the outbox relay and the Kafka consumer (context travels in Kafka headers) | Off by default (sampling 0.0) |
| **Vault (key provider)** | **Key management**: the server private key is not an environment variable; rotation without restart | The crypto algorithms are unchanged |
| **GitHub Actions** | **Every push is built and fully tested**, the image is built, the stack is smoke-tested | Does not deploy anything |

### PostgreSQL vs Redis vs Kafka: who owns what

| Data | Lives in | Why |
|---|---|---|
| Account balances, transactions, status | PostgreSQL | must be durable, consistent and constrained |
| Idempotency keys, nonces (replay protection) | PostgreSQL (`UNIQUE` constraints) | must never be forgotten and must be race-free |
| Audit trail, outbox, processed-event markers | PostgreSQL | written atomically with the state change they describe |
| Rate-limit counters, lockout state | Redis (TTL on every key) | shared across instances, disposable, fast |
| "A payment was settled" notifications to other systems | Kafka (fed from the outbox) | decoupled, replayable, asynchronous |

---

## Complete payment request flow

```
Request  POST /api/bridge/ingest
 1  Per-IP rate limit + failed-attempt lockout (Redis; local fallback)        -> 429 + Retry-After
 2  Request id, size/format validation                                         -> 400 / 422
 3  Idempotency fast path: packet hash already processed?                      -> original result (200)
 4  Decrypt: RSA-OAEP unwrap + AES-GCM tag check            (INTEGRITY)        -> 400
 5  Payload format validation                                                  -> 422
 6  Ed25519 signature check vs the sender's registered key  (AUTHENTICATION)   -> 401
 7  Replay check: timestamp window                                             -> 422
 8  Per-sender rate limit (authenticated senders only)                         -> 429
 9  Business validation (amount range, self-transfer)                          -> 422
10  Idempotency by payment id (sender, nonce): same content = original, different = 409
11  ONE PostgreSQL transaction:
      a. SELECT ... FOR UPDATE on both accounts, sorted by VPA (no deadlock)
      b. INSERT transaction row -> UNIQUE(packet_hash) and UNIQUE(sender, nonce) pick the winner of any race
      c. state machine: AUTHENTICATED -> VALIDATED -> PROCESSING
      d. atomic conditional debit (WHERE balance >= amount); insufficient funds -> REJECTED (committed)
      e. credit the receiver
      f. state machine -> SETTLED, audit rows for every step
      g. INSERT outbox event (PaymentSettled / PaymentRejected)       <- same transaction, Propagation.MANDATORY
    COMMIT, or ROLLBACK of everything
12  Response: SETTLED | REJECTED | DUPLICATE_DROPPED (+ request id)

Later, asynchronously and independently of the response:
13  Outbox relay claims pending rows (FOR UPDATE SKIP LOCKED) -> publishes to Kafka -> marks PUBLISHED
14  Consumer: processed_events check -> notifications + marker in ONE transaction -> offset commit
```

Nothing is "claimed" before step 11 commits, so a failure at any earlier point leaves the system exactly as it was and the client can retry the same request. Steps 13-14 can fail, lag or repeat without touching step 11's result.

> **Why accounts are locked *before* the insert (step 11a before 11b).** Found by running the ledger tests on a real PostgreSQL: inserting a row with a foreign key to `accounts` takes `FOR KEY SHARE` locks on those account rows. If two transactions insert first and lock second, each holds a key-share lock that the other's `FOR UPDATE` must wait for, and PostgreSQL reports `deadlock detected`. H2 does not behave this way, so the earlier H2-only tests passed. Locking first (in sorted order) removes the cycle.


## Security design

### Four separate concerns

| Concern | Question it answers | Mechanism | Where |
|---|---|---|---|
| **Authentication** | Who authorised this payment? | Ed25519 signature checked against the sender account's registered device public key | `PaymentSigner`, `BridgeIngestionService` step 4 |
| **Integrity** | Was it modified in transit? | AES-GCM tag (envelope) **and** the signature over the canonical payment fields | `HybridCryptoService`, `PaymentSigner` |
| **Replay protection** | Is this an old/stolen request being re-submitted? | `signedAt` window + permanent `UNIQUE(sender, nonce)` + same nonce with different content ⇒ 409 and an audit event | `FreshnessPolicy`, `transactions` table |
| **Idempotency** | Did we already process this exact request? | Packet hash and (sender, nonce), both `UNIQUE` in the database; the original result is returned | `IdempotencyService`, `SettlementService` |

A byte-identical replay is indistinguishable from a legitimate retry (for example after a lost response), so the system answers it with the *original* result and applies nothing. That is the correct idempotent behaviour and is what makes retries safe.

### Cryptography

- **AES-256-GCM** for the payload: authenticated encryption, tamper detection through the 128-bit tag. A fresh random AES key per packet plus a random 96-bit IV from `SecureRandom` means an IV can never repeat under a key (tested: 500 encryptions, 500 distinct IVs).
- **RSA-OAEP (SHA-256, MGF1-SHA-256)** wraps the AES key. No textbook RSA, no PKCS#1 v1.5 encryption. Keys must be ≥ 2048 bits (`KeyRing` rejects smaller).
- **Key id as AAD.** The key id travels in the packet and is authenticated by GCM, so it cannot be swapped without detection. It also selects the decryption key during rotation.
- **Opaque failures.** Every decryption problem is the same `CryptoException("Decryption failed")` with no cause: no padding or tag oracle, no plaintext in messages. Key and plaintext buffers are zeroed after use.
- **Hash vs encryption.** SHA-256 of the ciphertext is a *fingerprint* (the packet idempotency key), not a secret. There are **no passwords** in this system, so no password hashing is needed.
- **The PIN.** The old `pinHash` field was never verified server-side (and an unsalted hash of a 4-digit PIN is trivially brute-forceable). It is now deprecated, ignored, never stored or logged. PIN entry is a device-local step that unlocks the signing key; the server trusts the signature.
- The original algorithms (RSA-OAEP + AES-GCM) were already correct and are **unchanged**.

### Signatures

Canonical string (domain-separated, newline-delimited): `UPI-MESH-PAYMENT-V1 \n sender \n receiver \n amount(2dp) \n nonce \n signedAt`. Fields are validated against strict regexes first and `canonical()` rejects line breaks, so two different payments can never share a canonical form (delimiter-injection test included). Verification never throws on bad input: a malformed signature, key or payload simply does not verify. An unknown sender, a sender without a registered key and a bad signature are indistinguishable to the caller (no account enumeration).

### Nonce, timestamps and the packet id

- The **nonce** is a UUID chosen *and signed* by the sender; it is the payment id. `UNIQUE(sender_vpa, nonce)` is permanent, so replay protection does not depend on the freshness window; the window limits how old a payment may be when settled and bounds how long nonces would need to be kept if you ever prune them.
- Timestamps: older than `upi.mesh.packet-max-age-seconds` (default 24 h, because the mesh is offline-first) ⇒ `STALE_PACKET`; more than `upi.mesh.clock-skew-seconds` (default 5 min) in the future ⇒ `FUTURE_DATED`.
- Only **authenticated** requests consume a nonce, so an attacker cannot "burn" a victim's payment id with forged packets.
- The outer **`packetId`** is *advisory*. Mesh intermediates can rewrite it, so it is stored for correlation only and never used for a security decision. (Rejecting on `packetId` reuse would hand an attacker a trivial denial-of-service: relabel garbage with a victim's id.) Relabelling a packet does not create a second payment (tested).

### Double-spending and concurrency control

Implemented in `SettlementService`, using the database as the arbiter:

1. **Row locks** (`SELECT ... FOR UPDATE`) on both accounts, always in sorted VPA order, **before** anything else is written: concurrent A->B and B->A transfers cannot deadlock. (The order matters on PostgreSQL, see the note in the payment flow.)
2. **Unique constraints** decide races between identical requests (`packet_hash`, `(sender_vpa, nonce)`); the loser's transaction rolls back and it is answered with the winner's result.
3. **Atomic conditional debit**: `UPDATE ... SET balance = balance - :amt WHERE balance >= :amt`. The check and the write are one statement; `0` rows updated means insufficient funds.
4. **`CHECK (balance >= 0)`** in the schema as the last line of defence. (Mutation-tested: removing the conditional guard makes the SQL-level tests fail, and the CHECK constraint is what stops the overdraft.)
5. **Atomicity**: debit, credit, status, audit rows and the outbox event commit or roll back together.

Race audit summary: balance races -> 1,3,4; duplicate creation -> 2; replay races -> 2 (same constraint); lost updates -> row locks + `@Version`; transaction-state races -> the state machine plus the fact that a transaction row is only mutated by the one thread that inserted it. There are no OTP/login endpoints in this project, so there is no OTP-attempt race to guard.

### Explicit state machine

`AUTHENTICATED → VALIDATED → PROCESSING → SETTLED | REJECTED`, with `REJECTED` also reachable from every non-terminal state. `SETTLED` and `REJECTED` are terminal. `Transaction.transitionTo()` is the only way to change status (there is no public setter) and consults `TransactionStateMachine`; all 25 `from → to` pairs are tested exhaustively. A retry never reaches the state machine at all: it is answered from the stored result.

### Rate limiting and abuse protection

`AbuseProtection` (built on the `RateLimiter` interface):

| Rule | Default | Response |
|---|---|---|
| Per-IP, `/api/bridge/ingest` | 600/min | 429 + `Retry-After` |
| Per-IP, admin/demo endpoints | 120/min | 429 |
| Per-IP, other public endpoints | 300/min | 429 |
| Per-sender payments (after signature verification) | 30/min | outcome `RATE_LIMITED` → 429 |
| Failed ingest attempts per IP (bad ciphertext/signature/format) | 20 per 5 min ⇒ lockout 30 s, doubling to 15 min | 429 |
| Wrong admin token per IP | 5 per 5 min ⇒ lockout with the same backoff | 429 (even with the right token while locked) |

`/api/health` is never throttled. The client IP is `getRemoteAddr()`; `X-Forwarded-For` is **not** trusted (clients can forge it). **Where the counters live:** with `upi.redis.enabled=true` (the `prod` profile) in **Redis**, so all instances share one limit; otherwise in process memory (single instance). If Redis is unavailable the limiters fall back to local memory behind a circuit breaker. See [Redis responsibilities](#redis-responsibilities).

### Authorization of the API

Deny by default. Public: `/api/health`, `/api/server-key`, `/api/bridge/ingest` (self-authenticating via signatures) and `/api/transactions/by-packet/{hash}` (status only). Everything else under `/api` needs `X-Admin-Token`, compared in constant time on SHA-256 digests. Path tricks (`//`, `;`, `..`) are not on the allow-list, so they need the token too. When `UPI_DEMO_ENABLED=false` the demo/simulator endpoints answer 404.

### Error handling

One body shape, `ApiError {timestamp, status, code, message, requestId, details}`. Messages come from a fixed catalogue (`ErrorCode`); stack traces, SQL, class names, paths and crypto detail go to the server log only, tagged with the request id. Spring's own errors (bad JSON, wrong method, bad header...) are mapped too, so nothing falls through to a default error page. `server.error.include-*` are all off.

| Status | Code(s) |
|---|---|
| 400 | `MALFORMED_REQUEST`, `INVALID_PACKET` |
| 401 | `UNAUTHORIZED`, `INVALID_SIGNATURE` |
| 404 | `NOT_FOUND` |
| 405 / 415 | `METHOD_NOT_ALLOWED` / `UNSUPPORTED_MEDIA_TYPE` |
| 409 | `IDEMPOTENCY_CONFLICT` (payment id reused with different content) |
| 422 | `VALIDATION_FAILED`, `MALFORMED_PAYLOAD`, `INVALID_PAYMENT`, `STALE_PACKET`, `FUTURE_DATED` |
| 429 | `RATE_LIMITED` (with `Retry-After`) |
| 500 / 503 | `INTERNAL_ERROR` / `TEMPORARILY_UNAVAILABLE` (nothing was applied; retrying is safe) |

Business outcomes are HTTP 200 with an `outcome`: `SETTLED`, `REJECTED` (e.g. insufficient funds), `DUPLICATE_DROPPED`.

### Audit trail and observability

- `audit_events` rows (ids, states, reason **codes**, request id, bridge id; never ciphertext, keys, PINs, plaintext or tokens). State-change events are written **in the same DB transaction** as the state change. Non-state events (duplicates, replays, bad signatures, rate limits, failures whose main transaction rolled back) are written independently so they survive rollbacks.
- They answer: *why did it fail* (`reason_code`), *was it retried* (`DUPLICATE_DETECTED`), *was it replayed* (`NONCE_REUSE_CONFLICT`, `SIGNATURE_INVALID`, `STALE_PACKET`), *how did it change state* (`STATE_TRANSITION` with from/to).
- Every request has an `X-Request-Id` (a client value is accepted only if it is a safe identifier), present in the MDC on every log line, the response header, audit rows and error bodies.
- Structured `key=value` logs: operation, outcome, transaction id, abbreviated packet hash, bridge id, latency. `GET /api/metrics` (admin) exposes in-process counters and latencies. `GET /api/health` checks the database (503 if down). Prometheus metrics, health probes and tracing are described in [Observability](#observability).

---


---

## Idempotency, concurrency and replay protection

| | Mechanism | Where it is enforced |
|---|---|---|
| **Idempotency** (the same request must not apply twice) | Two keys, both `UNIQUE` in PostgreSQL: the packet hash and `(sender, nonce)`. The loser of a race gets a constraint violation, rolls back, and is answered with the winner's result | `SettlementService`, `BridgeIngestionService`, `V1/V2` |
| **Concurrency control** (two *different* payments must not overspend) | Row locks in sorted order + atomic conditional `UPDATE ... WHERE balance >= amount` + `CHECK (balance >= 0)`; optimistic `@Version` as a backstop | `SettlementService`, `AccountRepository` |
| **Replay protection** (an old/captured request must not be re-run) | Ed25519 signature over the payment fields (incl. nonce and timestamp), freshness window, permanent `UNIQUE(sender, nonce)`; nonce reuse with different content = `409` + audit event | `PaymentSigner`, `FreshnessPolicy`, `transactions` table |

Idempotency and concurrency control are **different problems**. Idempotency answers "have I already done *this exact* request?" (retries, duplicates). Concurrency control answers "can *two different* requests, running at the same time, corrupt shared state?" (a balance). A system needs both: ten identical requests must settle once (idempotency); two *different* ₹800 payments from ₹1000 must not both succeed (locking + atomic debit).

**Optimistic vs pessimistic locking.** Settlement uses *pessimistic* row locks because contention on one account is expected and a retry-on-conflict loop would add latency and complexity for a financial write. `@Version` (optimistic) remains on `Account` and `Transaction` as a safety net against any code path that bypasses the locks (`PostgresPaymentFlowTest` asserts that a stale write is rejected; it needs Docker/PostgreSQL and has not been executed by the author, see the verification status).

---

## Database architecture

Flyway owns the schema (`spring.jpa.hibernate.ddl-auto=none`); there is no manual DDL.

| Migration | Adds |
|---|---|
| `V1__baseline_schema.sql` | `accounts`, `transactions`, `UNIQUE(packet_hash)` (the schema of the original prototype) |
| `V2__integrity_idempotency_audit.sql` | `UNIQUE(sender_vpa, nonce)`, foreign keys, `CHECK`s (`balance >= 0`, `amount > 0`, no self-transfer, valid status), indexes, `audit_events`, device public key; legacy rows are back-filled before `NOT NULL` is added |
| `V3__outbox_and_consumer_idempotency.sql` | `outbox_events` (unique `event_id`, status/attempt `CHECK`s, polling index), `processed_events` (`PRIMARY KEY (consumer, event_id)`), `payment_notifications` |

* **Verified on both engines.** `AbstractLedgerContract` runs the real migrations and the settlement/outbox SQL protocol against H2 **and** PostgreSQL 16 (constraints, rollback, the 800+800 race, deadlock freedom, `SKIP LOCKED`, atomic payment+outbox).
* **Migration safety.** Columns are added nullable, back-filled, then constrained. The new `CHECK`/`FOREIGN KEY` constraints fail on data that already violates them; the pre-flight queries are in the header of `V2`. `prod` sets `baseline-on-migrate=false`, so an unversioned production schema is never silently adopted.
* **Connection safety (prod).** Hikari bounded pool; `lock_timeout=10s`, `statement_timeout=30s`, `idle_in_transaction_session_timeout=60s` are set on every connection, so a stuck session cannot hold row locks forever.
* H2 remains for dev/test only; the `prod` profile refuses an H2 URL.

---

## Redis responsibilities

Redis is used for **one thing**: state that is shared by all instances, expendable, and latency-sensitive. Each use case, and why Redis is the right place for it:

| Use case | Why Redis | TTL |
|---|---|---|
| **Per-IP and per-sender rate limits** (fixed window, one atomic Lua call: `INCR` + `PEXPIRE` + `PTTL`) | With N instances an in-memory limiter allows N x the limit. A shared counter enforces ONE limit. Proven by `RedisLimitersContractTest` (two instances share one limit; 16 threads never exceed it) | the window length |
| **Failed-attempt lockout with exponential backoff** (admin token guessing, invalid packets) | A brute-forcer must not escape a lock by hitting another instance | lock duration; level counter `window + max lock` |

**Considered and rejected:** caching duplicate results or nonces in Redis. The authoritative record must be PostgreSQL (a Redis restart would forget nonces and re-open the replay window), and the indexed lookup is cheap, so a cache would add staleness risk for little gain. Likewise balances, sessions/JWTs (there are none), and settlement state never go to Redis.

**Bounded growth.** Every key is created with a TTL; the Lua script repairs a counter that somehow lost its expiry; the compose Redis runs with `maxmemory 128mb` and `volatile-ttl` eviction and no persistence.

**If Redis is down or slow.** The request is never failed and never left unprotected: `ResilientRateLimiter`/`ResilientFailureTracker` fall back to the in-memory limiter behind a circuit breaker (Redis is skipped for 5 s after an error, then probed). During an outage limits are per-instance (effectively N x the limit): degraded, not absent. Short client timeouts (200 ms) keep a stalled Redis from stalling payments. Alert: `upi_redis_fallbacks_total`.

---

## Kafka and the transactional outbox

### The dual-write problem

A payment must (1) update PostgreSQL and (2) tell other services via Kafka. These are two separate systems with no shared transaction:

```
  write DB, then publish to Kafka    DB commits, process dies before publishing   -> event lost: money moved, nobody was told
  publish to Kafka, then write DB    Kafka accepts, DB write fails                -> event for a payment that never happened
  publish inside the DB transaction  Kafka outage                                 -> payments fail because a notification broker is down
```

### The transactional outbox

The event is written to a table **in the same database transaction** as the payment. A separate relay then publishes it:

```
payment transaction:  update balances + INSERT outbox_events   ── one commit: both exist or neither does
relay (background):   SELECT pending ... FOR UPDATE SKIP LOCKED  ->  send to Kafka, wait for ack  ->  mark PUBLISHED
```

* The event cannot be lost (it is as durable as the payment) and cannot describe a payment that was rolled back.
* `JpaOutboxWriter` uses `Propagation.MANDATORY`: writing an event outside a transaction throws, so the atomicity cannot be bypassed by mistake.
* **Delivery is at-least-once.** If the relay crashes after Kafka acknowledged but before its commit, the event is sent again. Therefore **consumers are idempotent**: `PaymentEventHandler` writes its side effect and a `processed_events` marker in one transaction, so a duplicate is a no-op, a concurrent duplicate rolls back, and a failure marks nothing.
* **Kafka down** is a non-event for payments: the relay pauses with exponential backoff (2 s to 60 s) *without* charging the event an attempt, so an outage of any length never dead-letters anything. A *permanently* failing event (e.g. too large) is retried with backoff and moved to `FAILED` after 5 attempts without blocking the others; an operator re-queues with `POST /api/admin/outbox/requeue-failed`.
* **Several instances** can run the relay at once: `SKIP LOCKED` gives each a disjoint batch and a crashed relay's rows become claimable again.
* **Poison messages** on the consumer side go straight to the dead-letter topic `payments.events.DLT`; transient failures are retried 3 times first.
* The message key is the payment id (ordering per payment); the event carries ids, amount and status, **no ciphertext, signature or keys**. It does contain the two VPAs, so treat the topic as personal data (ACLs, TLS).

Monitor with `upi_outbox_pending`, `upi_outbox_failed`, `upi_outbox_oldest_pending_seconds`.

---

## Observability

* **Health.** `GET :8081/actuator/health/liveness` and `/readiness` (readiness includes the database). The public API also has `GET /api/health`.
* **Metrics.** `GET :8081/actuator/prometheus`. Application series: `upi_payments_total{outcome}`, `upi_ingest_rejections_total{reason}`, `upi_idempotency_hits_total`, `upi_replay_conflicts_total`, `upi_ratelimit_rejections_total{endpoint}`, `upi_redis_fallbacks_total`, `upi_outbox_events_total{result}`, `upi_outbox_pending|failed|oldest_pending_seconds`, `upi_consumer_events_total{result}`, `upi_key_refresh_total{result}`, `upi_ingest_latency_seconds`, `upi_errors_total{type}`. Framework series come for free: `http_server_requests_seconds` (API latency histogram), Hikari pool, JVM, Kafka client metrics.
* **Tracing.** OpenTelemetry via Micrometer Tracing, **off by default** (`UPI_TRACING_SAMPLING=0.0`). With sampling on, the trace context is carried through Kafka headers, so *request -> outbox relay -> consumer* is one trace. `traceId` and `requestId` are on every log line.
* **Logs.** One structured `key=value` line per event (`event=ingest outcome=SETTLED txId=42 ...`). `LogHygieneTest` statically forbids passing secret-bearing variables (keys, tokens, ciphertext, signatures, payloads) to a logger; VPAs are masked (`a***e@demo`) and hashes abbreviated.
* **Separation.** Business code only talks to `OpsMetrics`; `MicrometerMetricsSink` is the single adapter to Micrometer, and a failing metrics backend can never break a payment.
* **Management port.** Actuator runs on its **own port (8081)**, exposes only `health,info,prometheus`, and is **not published** by Docker. Do not expose it publicly.

Try it: `docker compose -f docker-compose.yml -f docker-compose.observability.yml up -d --build`, then Prometheus at http://localhost:9090 (alert rules in `ops/prometheus/alerts.yml`) and Jaeger at http://localhost:16686. See `docs/OBSERVABILITY.md`.

---

## Key management

The cryptographic algorithms are unchanged (AES-256-GCM, RSA-OAEP-SHA256, Ed25519). What changed is **where keys come from**: a `KeyMaterialSource` abstraction with two implementations.

| Provider | Use | Key lives in |
|---|---|---|
| `env` | dev, tests, the local Docker stack | an environment variable (ephemeral key if unset in dev) |
| `vault` | production | HashiCorp Vault KV v2, fetched over TLS with a token or AppRole; refreshed every 5 min so **rotation needs no restart** |

Highlights: production never generates or defaults a key; `https://` is mandatory for Vault in prod; redirects are not followed; Vault failures at startup abort the boot, while a later refresh failure keeps the previous keys; key material is redacted in `toString()` and never appears in exceptions or logs. Details, ownership and the rotation runbook are in **[docs/KEY_MANAGEMENT.md](docs/KEY_MANAGEMENT.md)**.

| Concept | Meaning | Here |
|---|---|---|
| **Encryption** | hide data from anyone without the key; reversible | AES-256-GCM encrypts the payment, RSA-OAEP wraps the AES key |
| **Signing** | prove who created data and that it was not altered; anyone with the public key can verify | Ed25519 by the sender's device over the canonical payment fields |
| **Hashing** | one-way fingerprint, no key | SHA-256 of the ciphertext (idempotency key) and of the payment intent |
| **Key management** | generating, storing, distributing, using and destroying keys safely | `KeyMaterialSource`, Vault, `KeyRing` |
| **Key rotation** | replacing a key on a schedule or after a suspected leak without losing in-flight data | key ids in the packet (bound into GCM as AAD), `retired_keys`, `RefreshableKeyProvider` |

---

## Docker

```bash
scripts/generate-env.sh                       # once: creates .env with random secrets (never committed)
docker compose up -d --build                  # app + PostgreSQL + Redis + Kafka (prod profile)
docker compose ps                             # all services should become "healthy"
docker compose logs -f app                    # follow the application log
docker compose down                           # stop (data in the postgres-data volume is kept)
docker compose down -v                        # stop and DELETE the database volume
```

* **Services.** `postgres` (persistent volume), `redis` (password, no persistence, `maxmemory 128mb`), `kafka` (single-node KRaft), `app` (multi-stage image, non-root, JRE only).
* **Start-up order.** `app` waits for all three dependencies to be *healthy* (`pg_isready`, `redis-cli ping`, Kafka API versions). The app's own health check is the readiness probe (readiness includes the database).
* **Secrets.** None in the Dockerfile or compose files. Every credential is read from `.env`; compose aborts with a clear message if one is missing.
* **Ports.** Only `8080` (API) is published. PostgreSQL, Redis, Kafka and the management port `8081` are reachable only inside the compose network.
* **Demo on real infrastructure:** `docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build` then http://localhost:8080 (dev profile + demo + real Postgres/Redis/Kafka; **never expose it publicly**).
* **Observability overlay:** `-f docker-compose.observability.yml` adds Prometheus and Jaeger (bound to localhost).
* **Local-only still works:** `./mvnw spring-boot:run` needs none of this.
* **Tests with Docker:** `./mvnw test` starts throw-away PostgreSQL, Redis and Kafka containers automatically (Testcontainers) when Docker is available; without Docker those tests are skipped, not failed.
* The local stack uses the `env` key provider so it runs anywhere; for real production use `UPI_KEY_PROVIDER=vault`.

---

## CI/CD

`.github/workflows/ci.yml` runs on **every push and pull request** (no secrets needed):

1. **build-and-test**: Java 17 (Temurin), Maven dependency cache, `./mvnw verify` (compiles, runs *all* tests including the Testcontainers PostgreSQL/Redis/Kafka tests, packages the jar). A failing test fails the pipeline; reports and the jar are uploaded as artifacts.
2. **static-checks**: shell scripts parse, all compose files validate, no `.env`/key files are tracked.
3. **docker-image**: builds the image (cached) and checks that the production image **refuses to start** without configuration.
4. **compose-smoke**: generates throw-away secrets, brings up the *whole* stack, waits for every health check, calls `/api/health` and asserts that the admin API answers `401` without a token.

`release.yml` is **manual only** (`workflow_dispatch`): it re-runs the tests and publishes an image to GHCR. Nothing is deployed anywhere automatically. `dependabot.yml` keeps Maven, Actions and Docker dependencies current.

---

## Testing strategy and verification status

**Layers:** pure unit tests (crypto, signatures, state machine, rate limiting, outbox relay, consumer, key providers) -> database contract tests run on **both** H2 and real PostgreSQL (constraints, locking, concurrency, outbox claims) -> Redis contract tests against a real Redis -> Spring integration tests (full wiring) -> Kafka end-to-end tests with a real broker. Concurrency tests use start gates and exact assertions, time-based tests use injected clocks or polling (never fixed sleeps).

| Area | Representative tests |
|---|---|
| Security | `PaymentSignerTest`, `ReplayProtectionTest`, `ApiSecurityTest`, `ApiAdminLockoutTest`, `VaultKeyMaterialSourceTest` (key-provider failures), `SecretHygieneTest`, `LogHygieneTest` |
| Idempotency | `PaymentIdempotencyTest`, `PipelineLogicTest` (20 racing duplicates), contract tests (10 concurrent duplicates -> 1 row) |
| Concurrency | `DoubleSpendConcurrencyTest`, `PostgresPaymentFlowTest` (800+800, deadlock freedom, optimistic locking), contract tests (40-way overspend) |
| Database | `LedgerContractH2Test` + `LedgerContractPostgresTest` (migrations, constraints, rollback, `SKIP LOCKED`, atomic outbox) |
| Redis | `RedisLimitersContractTest` (shared limit across instances, TTL, lockout backoff), `ResilientLimitersTest` (outage + circuit breaker) |
| Kafka / outbox | `OutboxRelayTest` (retry, outage, poison, redelivery), `PaymentEventHandlerTest` (duplicate, failure), `OutboxFlowTest` (atomicity, Kafka down), `KafkaEndToEndTest` (real broker, duplicates, DLT) |
| API | `ApiSecurityTest` (400/401/404/405/409/422), `ApiRateLimitTest` (429) |

### Verification status: read this

This work was developed in a sandbox **without Maven Central, Docker, or Kafka**. What was and was not executed there:

* **Executed (JUnit 5, JDK 21, real servers): 202 tests, all passing.** Everything that does not need Spring Boot: crypto, signatures, state machine, rate limiting, the outbox relay and idempotent consumer logic, key providers (against an in-process fake Vault), metric naming, secret/log hygiene, **plus the ledger/outbox contract against H2 and a real PostgreSQL 16, and the Redis limiters against a real Redis 7.** The real service classes (`BridgeIngestionService`, `SettlementService`, ...) were also executed against in-memory repository fakes.
* **Type-checked only (against hand-written stubs), NOT executed: ** all `@SpringBootTest` classes, `ProductionStartupTest`, `OutboxFlowTest`, `PostgresPaymentFlowTest`, `KafkaEndToEndTest`, the Kafka/Redis/Spring wiring, the Dockerfile and compose files. Stub type-checking proves the code compiles against the API shapes I assumed, not that Spring/Hibernate/Kafka/Docker behave as assumed. Run `./mvnw clean test` and `docker compose up` to confirm.
* **Real bugs the verification found** (fixed): a PostgreSQL-only deadlock in the settlement lock order; admin endpoints that skipped the lockout check; a key-generation command that produced a format the application rejects; metrics not counted for unknown event types.

---

## Failure scenarios

| Scenario | What happens |
|---|---|
| **Request duplicated** (many bridges, many retries) | Fast path or the `UNIQUE` constraint; the loser is answered with the original transaction. Money moves once; one outbox event |
| **Network fails after the payment was processed** | Client retries the same request (or a re-encrypted copy with the same nonce) and gets the original result; or `GET /api/transactions/by-packet/{hash}` |
| **Two payments hit one account at once** | They serialise on the sender's row lock; the atomic conditional debit lets only what the balance covers succeed (₹1000, two ₹800: one `SETTLED`, one `REJECTED`, ₹200 left) |
| **Request replayed** | Identical bytes: original result, nothing applied. Same nonce, different content: `409` + audit. Old or future-dated: `422` |
| **Balance insufficient** | `REJECTED` (committed, balances untouched); a retry returns the same answer |
| **Database transaction fails** | Debit, credit, status, audit **and the outbox event** roll back together; nothing was "claimed"; the same request can be retried. Lock timeouts return `503` |
| **Database crashes mid-transfer** | PostgreSQL's atomicity: the uncommitted transaction never happened. After restart the client's retry either finds the committed result or processes the payment once |
| **PostgreSQL is down** | Payments cannot be processed (it is the source of truth) and return `503`/`500` without side effects; `/actuator/health/readiness` goes DOWN; clients retry safely. Redis, Kafka and the relay do not matter here |
| **Redis down / slow** | Requests are not failed; limits fall back to per-instance memory behind a circuit breaker (degraded, not absent); alert on `upi_redis_fallbacks_total` |
| **Kafka down** | Payments are unaffected. Events stay `PENDING` in the outbox, the relay pauses with backoff and publishes everything after recovery; alert on outbox lag |
| **DB commit succeeds but publishing fails** | That is exactly the case the outbox covers: the event is already durable in the same commit and will be published later |
| **Duplicate Kafka message** | The consumer's `processed_events` marker makes it a no-op |
| **Consumer fails** | Its transaction rolls back (nothing marked), Kafka retries 3 times, then the record goes to the dead-letter topic; poison messages skip the retries |
| **Signature invalid** | `401`, no transaction row, `SIGNATURE_INVALID` audit event, counts toward the failed-attempt lockout |
| **Encryption/decryption fails** | `400 INVALID_PACKET`, generic message, `DECRYPTION_FAILED` audit event |
| **Vault unreachable** | At startup: the application refuses to start. At runtime: the previously loaded keys keep working, `upi_key_refresh_total{result="refresh_failed"}` rises |
| **Unexpected exception** | `500 INTERNAL_ERROR` with only the request id; details in the server log; the packet is not burned |


## API reference

| Method | Path | Access | Purpose |
|---|---|---|---|
| GET | `/api/health` | public | liveness + database check (503 if DB down) |
| GET | `/api/server-key` | public | server RSA public key, `keyId`, algorithms |
| POST | `/api/bridge/ingest` | public (self-authenticating) | **the production endpoint** |
| GET | `/api/transactions/by-packet/{sha256hex}` | public | status of a packet (no accounts/amounts): lost-response recovery |
| GET | `/api/accounts`, `/api/transactions` | admin | dashboard data |
| GET | `/api/audit?transactionId=\|packetHash=` | admin | audit trail (latest 100 if no filter) |
| GET | `/api/metrics` | admin | in-process counters / latencies (JSON) |
| GET | `/api/admin/outbox` | admin | outbox status: pending / published / failed / oldest pending age |
| POST | `/api/admin/outbox/requeue-failed` | admin | put dead-lettered events back in the queue |
| GET | `:8081/actuator/health/{liveness,readiness}`, `:8081/actuator/prometheus` | internal network only | probes and Prometheus metrics (separate management port) |
| POST | `/api/demo/send` | admin, demo only | build a signed packet and inject it into the mesh |
| GET/POST | `/api/mesh/state`, `/gossip`, `/flush`, `/reset` | admin, demo only | simulator |

### Request format for `/api/bridge/ingest`

```json
{
  "packetId": "uuid-for-gossip-dedup-only",
  "keyId": "k1",
  "ttl": 2,
  "createdAt": 1731234567890,
  "ciphertext": "base64( RSA-OAEP(aes key) | 12-byte IV | AES-GCM(json + signature) )"
}
```

Optional headers: `X-Bridge-Node-Id` (sanitised), `X-Hop-Count` (clamped to 0–32; informational), `X-Request-Id`.

Response on a processed payment (HTTP 200):

```json
{ "outcome": "SETTLED", "packetHash": "…", "reason": null, "transactionId": 42,
  "status": "SETTLED", "retryAfterSeconds": null, "requestId": "…" }
```

`outcome` is one of `SETTLED`, `REJECTED`, `DUPLICATE_DROPPED`; failures are returned as `ApiError` with the status codes above.

---


---

## Interview map and guide

A longer guide with 22 question-and-answer pairs and the honest framing is in **[docs/INTERVIEW_GUIDE.md](docs/INTERVIEW_GUIDE.md)**. Quick map:

| Question | Code | Evidence |
|---|---|---|
| Prevent duplicate payments? | arbiter `INSERT` + `UNIQUE(packet_hash)`, `UNIQUE(sender, nonce)` | contract tests, `PipelineLogicTest`, `PaymentIdempotencyTest` |
| Prevent double spending? | sorted `FOR UPDATE` + atomic conditional debit + `CHECK (balance >= 0)` | contract tests (H2 + PostgreSQL), `DoubleSpendConcurrencyTest` |
| Prevent replay? | signature + freshness + permanent nonce uniqueness | `PaymentSignerTest`, `ReplayProtectionTest` |
| Why an outbox? | `SettlementService` writes the event in the payment transaction | `OutboxFlowTest`, contract tests (atomic commit/rollback) |
| Kafka down? | `OutboxRelay` pause/backoff | `OutboxRelayTest`, `OutboxFlowTest` |
| Duplicate Kafka message? | `PaymentEventHandler` + `processed_events` | `PaymentEventHandlerTest`, `KafkaEndToEndTest` |
| Redis down? | `Resilient*` decorators | `ResilientLimitersTest` |
| Key rotation? | `RefreshableKeyProvider`, key id as GCM AAD | `RefreshableKeyProviderTest`, `HybridCryptoServiceTest` |

---

## Production limitations

This is a prototype. Be honest about these in a review:

* **Not a bank-grade ledger.** Single currency, no double-entry bookkeeping, no reconciliation, no settlement with a real bank or NPCI, no regulatory controls (KYC, limits per day, fraud scoring), no HSM-backed PIN verification. It must not be described as real UPI infrastructure.
* **Spring-level, Docker and Kafka tests were not executed by the author of this change** (see verification status). CI will run them.
* **Device key onboarding does not exist.** Demo accounts receive simulated device keys; production needs enrolment (attestation, binding a key to a verified account, revocation, rotation).
* **The server key is decrypted in application memory.** Vault protects it at rest and in transit, but a KMS/HSM that performs the RSA operation without releasing the key is not implemented. No AWS KMS provider is included (the `KeyMaterialSource` interface is the extension point).
* **Single-node infrastructure in the Docker stack** (one PostgreSQL, one Redis, one Kafka broker, replication factor 1). No HA, failover, backups or point-in-time recovery are configured.
* **Redis outage degrades rate limiting** to per-instance limits, by design.
* **Outbox is at-least-once**, ordering is guaranteed per payment only, and the relay holds row locks while waiting (bounded) for Kafka acknowledgements; very high throughput would need a log-based CDC (e.g. Debezium) instead of polling.
* **The outbox, audit and idempotency tables grow forever.** Partitioning/archival is not implemented. The audit log is append-only by convention, not tamper-evident.
* **Kafka topic carries personal data** (VPAs, amounts) in clear text on the broker; the stack uses an unauthenticated PLAINTEXT listener inside the compose network. Use TLS, SASL and ACLs for anything real.
* **Admin access is one shared static token**; no users, roles or per-action audit.
* **Actuator has no authentication** and relies on network isolation of port 8081.
* **No TLS termination, CORS or security-header configuration** is provided; put a reverse proxy in front. `X-Forwarded-For` is deliberately not trusted.
* **Metrics are not alerting.** Example rules exist (`ops/prometheus/alerts.yml`) but no Alertmanager is wired.
* **A stale `security-hardening.patch` sits in the repository root** (an artefact of applying the earlier work); it is excluded from the Docker context and should simply be deleted (`git rm security-hardening.patch`).

---

## Honest limitations of the concept

I want this README to be useful to you when someone reviews the project, so let's be straight about what this design **does not** solve. These are not implementation bugs — they're inherent to "no internet, anywhere in the chain":

1. **The receiver has no way to verify the sender has the funds.** When sender hands receiver a phone showing "₹500 sent," it's an IOU, not a settled payment. If the sender's account is empty when the packet finally reaches the backend, the settlement will be `REJECTED` and the receiver is out ₹500 with no recourse. *This is why real offline UPI (UPI Lite) uses a pre-funded hardware-backed wallet* — to give cryptographic proof of available funds offline.
2. **A malicious sender can double-spend offline.** With ₹500 in their account, they could send a packet to Bob in basement A, walk to basement B, and send another ₹500 to Carol. Whichever packet hits the backend first wins; the other gets `REJECTED`. Same root cause as #1.
3. **Bluetooth in real life is hard.** Background BLE on Android is heavily throttled since Android 8. iOS peripheral mode is locked down. Two strangers' phones reliably forming a GATT connection while the apps aren't actively open is genuinely difficult and a lot of energy. This demo skips that problem entirely by simulating the mesh.
4. **Privacy / liability.** A stranger carries your encrypted transaction packet on their phone. They can't read it, but its existence is metadata. In a real deployment you'd want to think about regulatory disclosures and what happens if a device is seized.

For a college / portfolio project: name the concept honestly as **"mesh-routed deferred settlement"** rather than "real-time offline UPI," and you'll have a much stronger pitch. The cryptography and idempotency work here is real engineering and worth showing off.

---

## Troubleshooting

**`java: command not found`** — Install JDK 17+. On Windows, `winget install EclipseAdoptium.Temurin.17.JDK` or download from adoptium.net.

**Port 8080 already in use** — Change `server.port` in `application.properties`.

**First `mvnw.cmd` run hangs for a long time** — It's downloading Maven (~10 MB) then dependencies (~80 MB). Give it 2–3 minutes on a normal connection. After that, startup is ~5 seconds.

**`mvnw.cmd : The term 'mvnw.cmd' is not recognized`** — On PowerShell you need to prefix with `.\`: `.\mvnw.cmd spring-boot:run`.

**Tests fail intermittently** — The concurrency test is timing-sensitive. If it ever flakes, run it 3x; if it consistently fails on your hardware, file the actual failure output.

---

## License

Demo code, no license. Use it however you want for learning.
