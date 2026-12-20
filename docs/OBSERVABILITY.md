# Observability

## Where things are

| What | Where | Notes |
|---|---|---|
| Liveness / readiness | `http://<host>:8081/actuator/health/liveness` and `/readiness` | readiness includes the database |
| Prometheus metrics | `http://<host>:8081/actuator/prometheus` | scraped by Prometheus every 15 s |
| Public health | `GET /api/health` on the API port | database probe, no details |
| In-process JSON counters | `GET /api/metrics` (admin token) | quick look without Prometheus |
| Audit trail | `GET /api/audit?transactionId=...` (admin token) | business history of one payment |
| Outbox status | `GET /api/admin/outbox` (admin token) | pending / published / failed / lag |
| Traces | Jaeger UI, http://localhost:16686 (observability overlay) | needs `UPI_TRACING_SAMPLING` > 0 |

Port **8081 must never be published**: it has no authentication and relies on network isolation.

## Start it

```bash
scripts/generate-env.sh
docker compose -f docker-compose.yml -f docker-compose.observability.yml up -d --build
# Prometheus  http://localhost:9090   (Status -> Rules shows ops/prometheus/alerts.yml)
# Jaeger      http://localhost:16686
```

## Useful queries

```promql
sum by (outcome) (rate(upi_payments_total[5m]))                               # payments per second by outcome
sum by (reason)  (rate(upi_ingest_rejections_total[5m]))                      # why packets are rejected
rate(upi_idempotency_hits_total[5m])                                          # duplicates absorbed
increase(upi_replay_conflicts_total[1h])                                      # nonce reuse with different content
sum by (endpoint) (rate(upi_ratelimit_rejections_total[5m]))                  # rate-limit rejections
increase(upi_redis_fallbacks_total[5m])                                       # Redis outage indicator
upi_outbox_oldest_pending_seconds                                             # event publishing lag
upi_outbox_failed                                                             # dead-lettered events
sum by (result) (rate(upi_consumer_events_total[5m]))                         # consumer processed/duplicate/poison
histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{uri="/api/bridge/ingest"}[5m])))
hikaricp_connections_active / hikaricp_connections_max                        # connection pool saturation
```

## What the alerts mean

`ops/prometheus/alerts.yml` ships example rules: outbox lag, dead letters, Redis fallback, signature-failure spikes,
replay conflicts, settlement errors, key-refresh failures, API 5xx rate. Thresholds are illustrative; tune them to real
traffic. There is no Alertmanager in the stack.

## What is deliberately not recorded

Passwords, private/encryption keys, tokens, ciphertext, signatures, decrypted payloads and unmasked VPAs never reach logs,
metrics labels or span attributes. `LogHygieneTest` enforces the logging rule statically; `PaymentEventPayloadTest` and the
audit tests check that events and audit rows carry only ids, states and reason codes. Metric label values come from code
constants (bounded cardinality), never from user input.

## Reading a trace

With sampling on, one trace spans *HTTP request -> settlement transaction -> outbox relay publish -> Kafka -> consumer*,
because the trace context is propagated in Kafka headers (`spring.kafka.*.observation-enabled=true`). Every log line also
carries `traceId` and `requestId`; the `X-Request-Id` response header and the `requestId` in error bodies let you go from a
client report to the exact log lines and audit rows.
