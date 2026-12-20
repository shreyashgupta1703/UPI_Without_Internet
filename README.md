# UPI Offline Mesh — Demo

A Spring Boot backend that demonstrates **offline UPI payments routed through a Bluetooth-style mesh network**. You're in a basement with zero connectivity. You send your friend ₹500. Your phone encrypts the payment, broadcasts it to nearby phones, and the packet hops device-to-device until *some* phone walks outside, gets 4G, and silently uploads it to this backend. The backend decrypts, deduplicates, and settles.

This repo is the **server side** of that system, plus a software simulator of the mesh so you can demo the whole flow on a single laptop without any real Bluetooth hardware.

---

## Table of Contents

1. [What this demo proves](#what-this-demo-proves)
2. [How to run it](#how-to-run-it)
3. [The demo flow (step by step)](#the-demo-flow-step-by-step)
4. [Configuration and secrets](#configuration-and-secrets)
5. [Architecture](#architecture)
6. [Transaction flow](#transaction-flow)
7. [Security design](#security-design)
8. [Failure scenarios](#failure-scenarios)
9. [Database integrity and migrations](#database-integrity-and-migrations)
10. [API reference](#api-reference)
11. [Tests and verification status](#tests-and-verification-status)
12. [Interview map: question → code → test](#interview-map-question--code--test)
13. [Limitations (not production-ready yet)](#limitations-not-production-ready-yet)
14. [Production scaling: implemented now vs future](#production-scaling-implemented-now-vs-future)
15. [Honest limitations of the concept](#honest-limitations-of-the-concept)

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
- That's it. No database to install (an in-memory H2 is used by default), no Redis, no Maven (the wrapper handles it). Just Java.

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

### Run the tests

```cmd
mvnw.cmd test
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

## Configuration and secrets

**Nothing secret is stored in the repository.** Secrets come from environment variables (see [`.env.example`](.env.example)); `.env`, `*.pem`, `*.key` etc. are git-ignored. Spring Boot does not read `.env` files by itself, so export the variables in your shell or inject them from your process manager / container runtime / secret store.

| Variable | Purpose | Dev default | Production |
|---|---|---|---|
| `UPI_ENV` | `dev` or `prod` | `dev` | `prod` |
| `UPI_SERVER_PRIVATE_KEY` | base64 PKCS#8 RSA-2048+ private key | *empty → ephemeral key generated, lost on restart* | **required** |
| `UPI_SERVER_KEY_ID` | id of the current key (bound into GCM as AAD) | `k1` | e.g. `2026-12` |
| `UPI_RETIRED_PRIVATE_KEYS` | `kid:base64,kid2:base64` keys kept only to decrypt in-flight packets | empty | during rotation |
| `UPI_ADMIN_TOKEN` | guards admin endpoints (`X-Admin-Token` header) | *empty → admin endpoints open* | **required, ≥ 32 chars** |
| `UPI_DEMO_ENABLED` | demo accounts, simulator and `/api/demo/*` | `true` | **must be `false`** |
| `UPI_DB_URL` / `UPI_DB_USER` / `UPI_DB_PASSWORD` | database | in-memory H2 | your database |

Generate values:

```bash
openssl rand -base64 48                                                    # UPI_ADMIN_TOKEN
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 | openssl pkcs8 -topk8 -nocrypt -outform DER | base64 | tr -d '\n'   # UPI_SERVER_PRIVATE_KEY (must be PKCS#8)
```

**Fail-safe startup.** With `UPI_ENV=prod` the application **refuses to start** if the private key or a strong admin token is missing, or if the demo is enabled (`SecuritySettings`, `KeyRing`). Error messages name the *variable*, never its value, and carry no cause that could echo key material. In dev, a missing key produces an ephemeral key and a loud warning.

**Dashboard + admin token.** In dev with no `UPI_ADMIN_TOKEN` the dashboard works out of the box. If you set a token, the dashboard's own API calls need the `X-Admin-Token` header, so use it with `curl` or add the header to the page.

**H2 console** is **off** by default (it is a direct database back door). Enable it only for local debugging with `-Dspring.h2.console.enabled=true`.

**Key rotation procedure** (manual): generate a new key → set it as `UPI_SERVER_PRIVATE_KEY` with a new `UPI_SERVER_KEY_ID` → move the old one into `UPI_RETIRED_PRIVATE_KEYS` → after the maximum packet age (default 24 h) has passed, remove the old key. Packets carry their key id, so in-flight packets keep decrypting.

---

## Architecture

```
 sender phone (offline)                        mesh (untrusted phones)                    backend
┌──────────────────────────┐                ┌───────────────────────────┐        ┌──────────────────────────────────┐
│ PaymentInstruction       │                │ gossip packets between    │        │ POST /api/bridge/ingest          │
│  sender, receiver,       │   MeshPacket   │ phones; they can see only │  4G    │  rate limit → ingestion pipeline │
│  amount, nonce, signedAt │ ─────────────▶ │ ciphertext + keyId        │ ─────▶ │  → settlement (1 DB transaction) │
│  + Ed25519 SIGNATURE     │ (RSA-OAEP +    │ (cannot read or modify    │ bridge │  → audit events → response       │
│ encrypted for server key │  AES-256-GCM)  │  without detection)       │ node   └──────────────────────────────────┘
└──────────────────────────┘                └───────────────────────────┘
```

Stack: Spring Boot 3 / Java 17, Spring Data JPA, Flyway, H2 (default) — any SQL database with row locks and `CHECK`/`UNIQUE` constraints works.

| Package | Role |
|---|---|
| `core` | Pure Java, no Spring: `TransactionStatus` + `TransactionStateMachine`, `PaymentSigner` (Ed25519), `PaymentValidator`, `FreshnessPolicy`, `OpsMetrics`, `InputSanitizer` |
| `crypto` | `HybridCryptoService` (RSA-OAEP + AES-256-GCM), `KeyRing` (key loading, ids, rotation), `ServerKeyHolder` |
| `ratelimit` | `RateLimiter` interface, `InMemoryRateLimiter`, `FailureLockout` (exponential backoff), `AbuseProtection` facade |
| `service` | `BridgeIngestionService` (the pipeline), `SettlementService` (the money path), `IdempotencyService`, `AuditService`, `DemoService`, mesh simulator |
| `api` | `GlobalExceptionHandler` + `ApiError`/`ErrorCode`, `RequestContextFilter` (request ids, access log), `RateLimitInterceptor`, `AdminAuthInterceptor` |
| `model` | JPA entities and repositories (`Account`, `Transaction`, `AuditEvent`) |
| `controller` | REST endpoints and the dashboard |
| `resources/db/migration` | Flyway migrations `V1` (baseline) and `V2` (integrity, idempotency, audit) |

Pure-Java core classes are deliberately Spring-free so the security-critical logic can be unit-tested in isolation.

---

## Transaction flow

```
Request (POST /api/bridge/ingest)
 → Per-IP rate limit + lockout check (HTTP 429)                    RateLimitInterceptor
 → Request id assigned, size/format validation (HTTP 400/422)      RequestContextFilter, Bean Validation
 → Idempotency fast path: packet hash already processed?           → return ORIGINAL result
 → Decrypt: RSA-OAEP unwrap + AES-GCM tag check (INTEGRITY)        → HTTP 400 on any failure
 → Payload format validation                                       → HTTP 422
 → Signature verification (AUTHENTICATION)                         → HTTP 401
 → Replay check: timestamp window                                  → HTTP 422
 → Per-sender rate limit (authenticated senders only)              → HTTP 429
 → Business validation (amount range, self-transfer)               → HTTP 422
 → Idempotency check by payment id (sender, nonce)                 → same content: original result; different: HTTP 409
 → DB transaction ──────────────────────────────────────────────────────────────────────────┐
     INSERT transaction (UNIQUE constraints arbitrate concurrent duplicates)                 │
     SELECT … FOR UPDATE on both accounts, sorted by VPA (no deadlock)                       │
     Atomic conditional debit (WHERE balance >= amount)  →  insufficient: REJECTED           │
     Credit receiver                                                                        │
     State machine: AUTHENTICATED→VALIDATED→PROCESSING→SETTLED/REJECTED, audit row per step │
   COMMIT (or ROLLBACK of everything) ◀──────────────────────────────────────────────────────┘
 → Response (SETTLED | REJECTED | DUPLICATE_DROPPED) with request id
```

Nothing is "claimed" before the commit. A failure at any point leaves the system exactly as it was, so the client may always retry the same request.

---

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

1. **Unique constraints** decide races between identical requests (`packet_hash`, `(sender_vpa, nonce)`); the loser's transaction rolls back and it is answered with the winner's result.
2. **Row locks** (`SELECT … FOR UPDATE`) on both accounts, always in sorted VPA order, so concurrent A→B and B→A transfers cannot deadlock.
3. **Atomic conditional debit**: `UPDATE … SET balance = balance - :amt WHERE balance >= :amt`. The check and the write are one statement; `0` rows updated means insufficient funds.
4. **`CHECK (balance >= 0)`** in the schema as the last line of defence. (Mutation-tested: removing the conditional guard makes the SQL-level tests fail, and the CHECK constraint is what stops the overdraft.)
5. **Atomicity**: debit, credit, status and audit rows commit or roll back together.

Race audit summary: balance races → 2,3,4; duplicate creation → 1; replay races → 1 (same constraint); lost updates → row locks + `@Version` on accounts; transaction-state races → the state machine plus the fact that a transaction row is only mutated by the one thread that inserted it. There are no OTP/login endpoints in this project, so there is no OTP-attempt race to guard.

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

`/api/health` is never throttled. The client IP is `getRemoteAddr()`; `X-Forwarded-For` is **not** trusted (clients can forge it). **This limiter is in-process memory and therefore single-instance only**: see [Production scaling](#production-scaling-implemented-now-vs-future).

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
- Structured `key=value` logs: operation, outcome, transaction id, abbreviated packet hash, bridge id, latency. `GET /api/metrics` (admin) exposes in-process counters and latencies. `GET /api/health` checks the database (503 if down).

---

## Failure scenarios

| Scenario | What happens |
|---|---|
| **Request is duplicated** (many bridges, many retries) | Fast path finds the packet hash, or the `UNIQUE` constraint rejects the second insert; the loser is answered with the original transaction id and status (`DUPLICATE_DROPPED`). Money moves once. |
| **Network fails after the transaction was processed** | The client never saw the result. It retries the same request (same ciphertext, or even a re-encrypted copy with the same nonce) and gets the original result, or asks `GET /api/transactions/by-packet/{hash}`. No double charge. |
| **Two payments happen simultaneously from one account** | Both settle transactions serialise on the sender's row lock; the atomic conditional debit lets only payments the balance can cover succeed. Example: balance ₹1000, two ₹800 payments ⇒ one `SETTLED`, one `REJECTED`, final balance ₹200. |
| **Request is replayed** | Identical bytes ⇒ original result, nothing applied. Same nonce with different content ⇒ HTTP 409 and a `NONCE_REUSE_CONFLICT` audit event. Too old / from the future ⇒ 422. |
| **Balance is insufficient** | A `REJECTED` transaction with reason `INSUFFICIENT_FUNDS` is committed (balances untouched). Retrying the same payment returns the same answer. |
| **DB transaction fails / DB crashes mid-transfer** | Debit, credit, status and audit rows roll back together; no half-applied transfer exists. Nothing was "claimed", so the same request can be retried. Lock timeouts/deadlock victims return 503 `RETRY_LATER`. |
| **Signature is invalid** | HTTP 401, no transaction row, a `SIGNATURE_INVALID` audit event, and the caller's IP counts toward the failed-attempt lockout. |
| **Encryption/decryption fails** | HTTP 400 `INVALID_PACKET` with a generic message; `DECRYPTION_FAILED` audit event; the real reason is never revealed to the caller. |
| **Unexpected exception** | HTTP 500 `INTERNAL_ERROR` with the request id only; details in the server log; the packet is not burned. |

---

## Database integrity and migrations

Flyway owns the schema (`spring.jpa.hibernate.ddl-auto=none`). Previously the schema was regenerated by Hibernate on every start (`create-drop`) with no constraints beyond one unique index.

| Table | Constraints added in `V2` |
|---|---|
| `accounts` | `CHECK (balance >= 0)`, `version NOT NULL`, `device_public_key` |
| `transactions` | `UNIQUE(packet_hash)` (V1), `UNIQUE(sender_vpa, nonce)`, FKs to `accounts` for sender and receiver, `CHECK (amount > 0)`, `CHECK (sender_vpa <> receiver_vpa)`, `CHECK (hop_count >= 0)`, `CHECK (status IN (...))`, indexes on sender, receiver, `settled_at`, optimistic `version` |
| `audit_events` | new; FK to `transactions`, indexes on transaction, packet hash, request id, time |

**Migration safety.** `V2` adds columns as nullable, back-fills them (`nonce = 'legacy-<id>'`, `payment_fingerprint = packet_hash`) and only then adds `NOT NULL` and the new constraints. A database created by the old version is adopted at version 1 (`baseline-on-migrate`). The new `CHECK`/`FOREIGN KEY` constraints fail if existing data already violates them; the pre-flight queries are in the header of `V2__integrity_idempotency_audit.sql`. The migration is tested against a V1 database containing legacy rows.

---

## API reference

| Method | Path | Access | Purpose |
|---|---|---|---|
| GET | `/api/health` | public | liveness + database check (503 if DB down) |
| GET | `/api/server-key` | public | server RSA public key, `keyId`, algorithms |
| POST | `/api/bridge/ingest` | public (self-authenticating) | **the production endpoint** |
| GET | `/api/transactions/by-packet/{sha256hex}` | public | status of a packet (no accounts/amounts): lost-response recovery |
| GET | `/api/accounts`, `/api/transactions` | admin | dashboard data |
| GET | `/api/audit?transactionId=\|packetHash=` | admin | audit trail (latest 100 if no filter) |
| GET | `/api/metrics` | admin | counters / latencies |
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

## Tests and verification status

**Be clear about what has actually been run.** The hardening was developed in a sandbox where Maven Central was unreachable, so the Spring Boot test classes could **not** be executed there. Everything below is labelled accordingly. **Please run `./mvnw test` yourself** before relying on the Spring-level tests.

### Executed in the authoring sandbox (JUnit 5 + real H2 engine, JDK 21, no Spring)

| Test class | What it proves |
|---|---|
| `db.LedgerSchemaIntegrityTest` | Runs the real `V1`+`V2` migrations on H2: legacy-data backfill; `UNIQUE` on packet hash and (sender, nonce); foreign keys; `CHECK`s; rollback atomicity; **800 + 800 from ₹1000 (25 rounds) ⇒ exactly one succeeds**; 40 concurrent ₹100 ⇒ exactly 10; opposite-direction transfers (no deadlock, money conserved); 10 concurrent duplicates ⇒ one row, debited once |
| `service.PipelineLogicTest` | The **real** ingestion/settlement/idempotency/audit services over in-memory fake repositories: every gate and outcome, conflicts, re-encrypted retries, rate limits, error non-leakage, retry-after-failure, concurrent duplicates and overspend attempts. Does **not** exercise real transactions/rollback |
| `crypto.HybridCryptoServiceTest`, `crypto.KeyRingTest` | round-trip, bit-flips in every region, truncation, wrong key, AAD/key-id binding, IV uniqueness, rotation, legacy packets, no leakage in errors, fail-fast prod config |
| `core.PaymentSignerTest`, `core.PaymentValidatorTest`, `core.FreshnessPolicyTest`, `core.TransactionStateMachineTest` | signatures (valid/forged/modified/malformed/injection), validation, time window boundaries, exhaustive state transitions |
| `ratelimit.*`, `config.SecuritySettingsTest` | limit reached / reset / isolation / 16-thread exactness with an injected clock (no sleeps), exponential lockout, startup validation |
| `TransactionLifecycleTest`, `SecretHygieneTest` | entity state guard (run against stub JPA annotations); repository scan for committed keys and `.gitignore` coverage |

Mutation checks were run: removing the conditional debit, the signature check, the nonce-conflict check or the freshness check each makes the relevant tests fail.

### Written, type-checked against hand-written API stubs, **NOT executed** (need Maven)

`PaymentIdempotencyTest`, `DoubleSpendConcurrencyTest` (through the full Spring stack, incl. a forced failure after debit/credit and a successful retry), `ReplayProtectionTest`, `AuditTrailTest`, `ApiSecurityTest`, `ApiAdminLockoutTest`, `ApiRateLimitTest` (HTTP 429), `SenderRateLimitTest`, `ProductionStartupTest`, and the adapted `IdempotencyConcurrencyTest`. Stub type-checking only proves they compile against the API shapes I assumed; they have not run against real Spring, Hibernate or Flyway.

```bash
./mvnw test        # everything
```

---

## Interview map: question → code → test

| Question | Answer in code | Evidence |
|---|---|---|
| How do you prevent duplicate payments? | Arbiter `INSERT` in `SettlementService.settle`; `UNIQUE(packet_hash)` and `UNIQUE(sender_vpa, nonce)` in `V1/V2`; resolution in `BridgeIngestionService` | `LedgerSchemaIntegrityTest` (concurrent duplicate tests), `PipelineLogicTest`, `PaymentIdempotencyTest` |
| How do you prevent double spending? | Sorted `FOR UPDATE` + atomic conditional debit + `CHECK (balance >= 0)` | `LedgerSchemaIntegrityTest` (800+800), `DoubleSpendConcurrencyTest` |
| How do you prevent replay attacks? | Signature over canonical fields + `FreshnessPolicy` + permanent `UNIQUE(sender, nonce)` | `PaymentSignerTest`, `FreshnessPolicyTest`, `PipelineLogicTest`, `ReplayProtectionTest` |
| Network fails after the payment? | Idempotent retry returns the original result; `GET /api/transactions/by-packet/{hash}` | `PipelineLogicTest`, `PaymentIdempotencyTest`, `ApiSecurityTest` |
| Two requests hit the same account at once? | Row locks in canonical order + atomic debit | `LedgerSchemaIntegrityTest`, `DoubleSpendConcurrencyTest` |
| How are encryption keys protected? | Environment-supplied, validated at startup, ids + rotation, never logged (`KeyRing`, `SecuritySettings`, `.gitignore`, `.env.example`) | `KeyRingTest`, `SecuritySettingsTest`, `SecretHygieneTest`, `ProductionStartupTest` |
| Same request 10 times? | One logical transaction | `PipelineLogicTest` (20 threads), `LedgerSchemaIntegrityTest` |
| Attacker modifies the request? | GCM tag + Ed25519 signature | `HybridCryptoServiceTest` (bit flips), `PaymentSignerTest`, `PipelineLogicTest` |
| Database crashes during a transfer? | Single DB transaction; rollback of debit, credit, status, audit | `LedgerSchemaIntegrityTest.failure_mid_transfer_rolls_back…` (SQL level), `DoubleSpendConcurrencyTest` (service level, not yet executed) |

---

## Limitations (not production-ready yet)

Be honest about these in a review:

- **Spring-level tests were not executed** where this work was done (see above). Run them.
- **Device key onboarding does not exist.** Demo accounts receive simulated device keys at startup. A real deployment needs enrollment (attestation, binding a key to a verified account, revocation, rotation); the schema has the column, nothing else.
- **Rate limiting is per-process memory.** Multiple instances multiply the limits; limits reset on restart. A Redis implementation of `RateLimiter` is future work.
- **Admin authentication is one shared static token**: no users, roles, rotation tooling or audit of who used it.
- **Server RSA key is read from an environment variable.** Environment variables can leak through process listings and crash dumps; production should use a KMS/HSM or secret manager and never export the key into a general environment.
- **The audit table is append-only by convention**, not tamper-evident (no hash chain, no database trigger). A DBA can edit it.
- **Idempotency/nonce records grow forever** (one row per payment). Partitioning/archival is future work; the freshness window would let you prune safely only after redefining the retention rule.
- **Default database is in-memory H2** (data lost on restart); migrations are tested on H2 only. PostgreSQL needs `flyway-database-postgresql` and a driver, and has not been tried.
- **Hibernate schema validation is off** (`ddl-auto=none`) because it could not be exercised here; switching to `validate` once the app runs is recommended.
- **Money handling is single-currency `NUMERIC(19,2)`**, no ledger double-entry, reconciliation or settlement with a real bank.
- **No TLS configuration, CORS policy or security headers** are provided; terminate TLS in front of the app.
- **`X-Forwarded-For` is not trusted**, so behind a proxy all clients may look like one IP unless the container is configured for the proxy.
- **Metrics are in-process counters**, not Prometheus/OpenTelemetry.
- The inherent limitations of offline payments are listed at the end of this document and are unchanged.

---

## Production scaling: implemented now vs future

**IMPLEMENTED NOW**

- Database-enforced idempotency (packet hash, payment id), replay protection, non-negative balances, referential integrity, valid statuses, indexes for the lookup paths used.
- Row locking in canonical order, atomic conditional updates, short transactions (one payment each; cryptography is done *before* the transaction opens).
- Explicit state machine, transactional audit trail, structured logs with request ids, health check, basic counters.
- Environment-based secrets with fail-fast production validation, key ids and a rotation path.
- Single-instance rate limiting and lockout behind an interface.
- Flyway migrations.

**FUTURE PRODUCTION IMPROVEMENT** (not implemented; do not claim otherwise)

- Redis (or similar) implementation of `RateLimiter` for distributed limits.
- KMS/HSM-held server key; automated key rotation.
- Device enrollment and key revocation service.
- PostgreSQL with connection-pool tuning, read replicas for dashboards, partitioned `transactions`/`audit_events`.
- Asynchronous work (queue) only if settlement needs to call slow external systems; today settlement is a fast local transaction and does not need one.
- Prometheus/OpenTelemetry metrics and tracing; alerting on lockout/replay spikes.
- Tamper-evident audit log (hash chain or WORM storage); real RBAC for operators.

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
