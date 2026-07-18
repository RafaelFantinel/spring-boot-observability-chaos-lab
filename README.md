# spring-observability-lab

Full observability stack for Spring Boot: Micrometer, Prometheus, Grafana dashboards and OpenTelemetry tracing — plus a hypothesis-driven chaos engineering scenario with Toxiproxy.

## Table of contents

- [Architecture](#architecture)
- [Observability features](#observability-features)
- [Prerequisites](#prerequisites)
- [Quick start](#quick-start)
- [API](#api)
- [Metrics](#metrics)
- [Distributed tracing](#distributed-tracing)
- [Structured logs & correlation ID](#structured-logs--correlation-id)
- [Dashboards as code](#dashboards-as-code)
- [Chaos engineering scenario](#chaos-engineering-scenario)
- [Tests](#tests)
- [Project layout](#project-layout)
- [Design decisions](#design-decisions)
- [Troubleshooting](#troubleshooting)

## Architecture

```
                    ┌────────────┐   OTLP    ┌────────┐
                    │            │──────────▶│ Tempo  │◀─┐
 load.sh ──────────▶│  Spring    │           └────────┘  │ traces
 (traffic)          │  Boot app  │   scrape  ┌──────────┐│
                    │            │◀──────────│Prometheus│┼─▶ Grafana
                    └─────┬──────┘           └──────────┘│  (dashboards
                          │ HTTP                         │   as code)
                    ┌─────▼──────┐
                    │ Toxiproxy  │◀── chaos/run-chaos.sh (toxics)
                    └─────┬──────┘
                    ┌─────▼──────┐
                    │  WireMock  │  (payment service stub)
                    └────────────┘
```

The app exposes `POST /api/orders`, which charges a fake payment service (WireMock). The payment call goes **through Toxiproxy**, so network failures can be injected without touching the app — the same pattern used to chaos-test real service dependencies.

## Observability features

| Feature | Implementation |
|---|---|
| RED + JVM + custom metrics | Micrometer → `micrometer-registry-prometheus`, scraped at `/actuator/prometheus` |
| Business metrics | `orders.created`, `orders.failed` counters; `payment.charge` timer with percentile histogram |
| Distributed tracing | `micrometer-tracing-bridge-otel` + OTLP exporter → Grafana Tempo, 100% sampling |
| Structured JSON logs | Logback + logstash-encoder; every line carries `correlationId`, `traceId`, `spanId` |
| Correlation ID propagation | `CorrelationIdFilter`: accepts/generates `X-Correlation-Id`, injects into MDC, echoes in response |
| Dashboards as code | Grafana auto-provisioned from versioned JSON in `docker/grafana/dashboards/` |
| Chaos engineering | Toxiproxy between app and payment stub; scripted scenarios in `chaos/` |

## Prerequisites

- Docker + Docker Compose v2
- (optional, for running tests locally) JDK 21 + Maven 3.9

## Quick start

```bash
docker compose up -d --build
```

| Service | URL | Notes |
|---|---|---|
| App | http://localhost:8080 | main service |
| Grafana | http://localhost:3000 | anonymous admin, no login |
| Prometheus | http://localhost:9090 | Status → Targets: `app:8080` must be UP |
| Toxiproxy admin API | http://localhost:8474 | used by chaos scripts |
| Tempo | http://localhost:3200 | queried via Grafana Explore |

Smoke test:

```bash
curl -si -X POST localhost:8080/api/orders \
  -H 'Content-Type: application/json' \
  -d '{"item":"widget","amount":19.90}'
# HTTP/1.1 201 — note the X-Correlation-Id response header
```

Tear down:

```bash
docker compose down
```

## API

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/orders` | Creates an order; charges the payment service. `201` on success, `400` on invalid body, `503` when payment is unavailable |
| `GET` | `/api/orders/{id}` | Fetches an order; `404` if unknown |
| `GET` | `/actuator/health` | Liveness/readiness |
| `GET` | `/actuator/prometheus` | Metrics scrape endpoint |

Request body for `POST /api/orders`:

```json
{ "item": "widget", "amount": 19.90 }
```

## Metrics

Useful PromQL over the exported metrics (try in Prometheus or Grafana Explore):

```promql
# Request rate by endpoint
sum by (uri) (rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[1m]))

# p95 latency
histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))

# 5xx error ratio
sum(rate(http_server_requests_seconds_count{status=~"5.."}[1m]))
  / sum(rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[1m]))

# Payment dependency latency p95 (custom timer)
histogram_quantile(0.95, sum by (le) (rate(payment_charge_seconds_bucket[1m])))

# Business throughput
rate(orders_created_total[1m])
rate(orders_failed_total[1m])
```

Custom metrics are registered in code: counters in `OrderController`, the `payment.charge` timer (with percentile histogram) in `PaymentClient`.

## Distributed tracing

- Spring MVC server spans and `RestClient` client spans are created automatically by Micrometer Observation and bridged to OpenTelemetry.
- Export: OTLP/HTTP to Tempo (`OTLP_ENDPOINT`), sampling probability `1.0` (lab setting; lower it in production).
- Explore: Grafana → **Explore** → datasource **Tempo** → Search by service `observability-lab`. A `POST /api/orders` trace shows the nested payment HTTP span — with latency toxics active, that span visibly stretches.

## Structured logs & correlation ID

All logs are single-line JSON on stdout (`logback-spring.xml`):

```json
{"@timestamp":"...","message":"Order 02c5... created with payment status APPROVED",
 "logger_name":"dev.fantinel.obslab.web.OrderController","level":"INFO",
 "service":"observability-lab","correlationId":"1d423a89-...","traceId":"6f0a...","spanId":"9c1b..."}
```

Flow: `CorrelationIdFilter` reads `X-Correlation-Id` from the request (or generates a UUID) → puts it in the MDC → every log line of that request carries it → the response echoes the header back to the caller.

Follow one request end-to-end:

```bash
CID=$(curl -si -X POST localhost:8080/api/orders \
  -H 'Content-Type: application/json' -d '{"item":"widget","amount":9.90}' \
  | grep -i x-correlation-id | tr -d '\r' | cut -d' ' -f2)

docker logs obslab-app 2>&1 | grep "$CID"
```

The same lines contain `traceId` — paste it into Grafana → Explore → Tempo → TraceQL to jump from logs to the distributed trace.

## Dashboards as code

Dashboards live in the repo and are provisioned automatically — no clickops, reviewable in PRs:

- `docker/grafana/dashboards/app-overview.json` — request rate by URI, latency p50/p95/p99, 5xx error ratio (with threshold), payment dependency latency, orders created vs failed, Tomcat threads.
- `docker/grafana/dashboards/jvm.json` — heap used/max, GC pause, live/peak threads, process/system CPU.

Provisioning config: `docker/grafana/provisioning/` (datasources Prometheus + Tempo, dashboard file provider with 30s reload). Edit the JSON, wait ~30s (or restart Grafana), changes appear.

## Chaos engineering scenario

Hypothesis-driven experiment, following chaos engineering practice (steady state → hypothesis → inject → observe → restore).

**1. Steady state** — generate continuous traffic and watch the *App Overview* dashboard for a couple of minutes:

```bash
./chaos/load.sh 5        # ~5 req/s; Ctrl+C to stop
```

Baseline expected: p95 well under 200ms, 0% errors, `payment.charge` p95 ≈ 50–80ms.

**2. Hypothesis** — *if the payment dependency degrades to ~2.5s latency (client read timeout is 3s), part of the requests will fail fast with `503`, `orders_failed_total` will grow, and the service will remain responsive — no thread exhaustion, no cascading failure.*

**3. Inject failure**:

```bash
./chaos/run-chaos.sh latency    # 2500ms ± 500ms on the payment proxy
```

Other scenarios:

| Command | Failure mode | Expected behavior |
|---|---|---|
| `latency` | +2.5s ± 500ms | mixed outcome: slow 201s and 503s (read timeout at 3s) |
| `timeout` | connection data cut after 100ms | fast 503s on every order |
| `down` | proxy disabled (connection refused) | immediate 503s |
| `status` | — | show proxy + active toxics |
| `reset` | — | remove toxics, restore steady state |

**4. Observe** — on the *App Overview* dashboard: p95 climbs to ~3s, 5xx ratio goes red, `payment.charge` p95 pins at the timeout ceiling, `orders_failed` rate rises, Tomcat busy threads grow but stay bounded. In Tempo, open a slow trace and see the payment span consuming the entire duration. Grep the app logs by the correlation ID of any failed request.

**5. Restore steady state**:

```bash
./chaos/run-chaos.sh reset
```

Metrics should return to baseline within seconds — that recovery curve is visible on the dashboard.

## Tests

```bash
mvn test
```

- `ObservabilityLabApplicationTests` — context bootstraps with full instrumentation.
- `CorrelationIdFilterTest` — reuses incoming correlation id; generates one when missing; always cleans the MDC.

## Project layout

```
src/main/java/dev/fantinel/obslab/
  ObservabilityLabApplication.java
  web/OrderController.java         # endpoints + business counters
  web/CorrelationIdFilter.java     # X-Correlation-Id -> MDC -> response
  payment/PaymentClient.java       # RestClient with tight timeouts + payment.charge timer
src/main/resources/
  application.yml                  # actuator, histogram buckets, OTLP endpoint
  logback-spring.xml               # JSON logs with correlationId/traceId/spanId
docker/
  prometheus/prometheus.yml        # 5s scrape of /actuator/prometheus
  tempo/tempo.yaml                 # OTLP receiver, local storage
  grafana/provisioning/            # datasources + dashboard provider
  grafana/dashboards/*.json        # dashboards as code (versioned)
  toxiproxy/proxies.json           # payment proxy bootstrap
  wiremock/mappings/payment.json   # payment stub (200 APPROVED, 50ms)
chaos/
  run-chaos.sh                     # latency | timeout | down | reset | status
  load.sh                          # traffic generator
```

## Design decisions

- **Tight client timeouts (2s connect / 3s read)** — deliberate: they turn dependency latency into fast, observable failures instead of hung threads. The chaos latency value (2.5s ± 500ms) straddles the read timeout on purpose so both slow-success and timeout paths show up.
- **`503` instead of `500` on payment failure** — the failure is a dependency outage, not an app bug; the app degrades explicitly and stays healthy.
- **100% trace sampling** — lab setting for guaranteed trace availability; production would sample.
- **Toxiproxy bootstrapped from config file** — the `payment` proxy exists as soon as the stack is up; chaos scripts only add/remove toxics.
- **WireMock as the dependency** — deterministic downstream (fixed 50ms, always approves) so every anomaly seen during chaos is attributable to the injected failure.

## Troubleshooting

| Symptom | Check |
|---|---|
| Prometheus target DOWN | first scrape may race app startup; auto-recovers in ≤5s. Else: `docker logs obslab-app` |
| Empty dashboards | no traffic yet — run `./chaos/load.sh` |
| No traces in Tempo | `docker logs obslab-tempo`; app env `OTLP_ENDPOINT` must be `http://tempo:4318/v1/traces` |
| `run-chaos.sh` fails to connect | Toxiproxy admin must answer on `localhost:8474` (`docker ps`, port conflict?) |
| All orders 503 with no toxics | `./chaos/run-chaos.sh status` — proxy may be disabled from a previous `down`; `reset` fixes |
