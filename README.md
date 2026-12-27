# Tomato Live

Order dispatch and live tracking backend for a food delivery service.
Java 21, Spring Boot 3.3, PostgreSQL. One deployable, clear modules.

- **Live API docs (OpenAPI / Swagger UI):** `/docs`
- **Health:** `/health`
- Architecture, trade-offs and scaling notes: [ARCHITECTURE.md](ARCHITECTURE.md)
- Prep notes for the walkthrough: [docs/WALKTHROUGH.md](docs/WALKTHROUGH.md)

## What it does

1. A customer places an order (`POST /api/orders`, idempotent). It starts `PLACED`.
2. A mock payment provider sends a **signed webhook**. Only a verified `payment.succeeded` moves the order to `ACCEPTED`.
3. The restaurant marks it `READY`. That enqueues a dispatch job. **Dispatch never runs inside an HTTP request.**
4. A worker offers the order to the nearest free rider inside the radius, one rider at a time. The rider has **30 seconds** to accept, otherwise the offer expires and the next rider is tried.
5. The rider picks up and delivers. The customer watches status, rider position and a live ETA over **SSE**.

## Run locally

Prerequisites: Docker (easiest) or Java 21 + Maven + a local Postgres.

```bash
docker compose up --build          # Postgres + the app on http://localhost:8080
open http://localhost:8080/docs
```

Without Docker for the app:

```bash
docker compose up db -d
cp .env.example .env   # and export the variables, or set them in your IDE run configuration
mvn spring-boot:run
```

Tests: `mvn test` (unit tests always run; `DispatchRaceTest` uses Testcontainers and is skipped if Docker is not available).

## Configuration (environment variables)

| Variable | Purpose | Default |
|---|---|---|
| `DB_HOST` `DB_PORT` `DB_NAME` `DB_USER` `DB_PASSWORD` | Postgres connection | localhost / 5432 / tomato / tomato / tomato |
| `DB_PARAMS` | extra JDBC params, e.g. `?sslmode=require` for Neon | empty |
| `JWT_SECRET` | HS256 signing secret (set a long random value) | dev-only value |
| `ADMIN_BOOTSTRAP_KEY` | allows `POST /api/auth/register` with `role=admin` via `X-Admin-Key` | empty (admin registration off) |
| `EVAL_ENABLED` | enables `POST /api/eval/actors` | `false` |
| `MOCK_PAYMENTS_ENABLED` | enables `POST /api/payments/mock/pay` (demo) | `false` |
| `PAYMENT_WEBHOOK_SECRET` | webhook HMAC secret | `whsec_aiopen_r2_test` (the public test secret from the brief) |
| `ANTHROPIC_API_KEY` / `SUPPORT_MODEL` | optional: lets Claude phrase support answers (tool use) | empty / `claude-sonnet-4-6` |
| `DISPATCH_RADIUS_KM` `OFFER_TTL_SECONDS` `DISPATCH_WORKERS` | dispatch tuning | 8 / 30 / 4 |
| `RATE_LIMIT_RPS` | per-caller token bucket, `0` disables | 100 |

`.env` is git-ignored. Only `.env.example` is committed.

## Test logins

Everything is a JWT (`Authorization: Bearer <token>`).

- **Test hook** (needs `EVAL_ENABLED=true`): `POST /api/eval/actors` returns ready-made riders, restaurants and customers with tokens.
- **Register your own:** `POST /api/auth/register` `{"name": "Asha", "role": "customer"}` returns `{id, role, token}`. Restaurants also need `lat` and `lng`. Admin needs header `X-Admin-Key: <ADMIN_BOOTSTRAP_KEY>`.

```bash
BASE=http://localhost:8080
curl -s $BASE/api/eval/actors -H 'content-type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}' > actors.json
# pick tokens/ids out of actors.json, then:
curl -s -X POST $BASE/api/orders -H "Authorization: Bearer $CUSTOMER" -H "Idempotency-Key: demo-1" \
  -H 'content-type: application/json' \
  -d '{"restaurant_id":"'$RESTAURANT_ID'","items":[{"name":"Dosa","quantity":2,"price":90}]}'
curl -s -X POST $BASE/api/payments/mock/pay -H "Authorization: Bearer $CUSTOMER" \
  -H 'content-type: application/json' -d '{"order_id":"'$ORDER_ID'"}'      # order becomes ACCEPTED
curl -s -X POST $BASE/api/orders/$ORDER_ID/status -H "Authorization: Bearer $RESTAURANT" \
  -H 'content-type: application/json' -d '{"status":"READY"}'               # dispatch starts
curl -s $BASE/api/riders/$RIDER_ID/offers -H "Authorization: Bearer $RIDER"  # offer appears within about a second
```

## API summary

Full request/response schemas are in the OpenAPI docs at `/docs`.

| Endpoint | Who | Notes |
|---|---|---|
| `POST /api/orders` | customer | `Idempotency-Key` header. 201 new, 200 replay, 422 if the key is reused with a different body |
| `GET /api/orders`, `GET /api/orders/:id` | party to the order | includes `tracking` (rider location, ETA) |
| `POST /api/orders/:id/status` | restaurant / rider / customer / admin | `{"status": "READY"}`, illegal moves are 409 `ILLEGAL_TRANSITION` |
| `POST /api/riders/:id/location` | rider | `{"lat","lng"}` every ~5 s |
| `GET /api/riders/:id/offers` | rider | `{"offers":[{"offer_id","order_id",...}]}` |
| `POST /api/riders/:id/offers/:offerId/accept` | rider | 409 when expired, taken, or at capacity |
| `POST /api/riders/:id/offers/:offerId/reject` | rider | order moves to the next rider immediately |
| `POST /api/payments/webhook` | payment provider | signed, see below |
| `GET /api/orders/:id/track` | party to the order | SSE, see below |
| `POST /api/support/ask` | customer | grounded AI answer |
| `GET /api/support/delay-report` | admin | delay reasons for all active orders |
| `GET /api/admin/invariants` | admin | double-assignment and capacity self-check |
| `POST /api/eval/actors` | public, flag-gated | test hook |

All errors use one shape: `{"error": {"code", "message", "details", "request_id"}}`.

### Payment webhook

`POST /api/payments/webhook`, header `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`.
The HMAC is computed over the raw request bytes with a constant-time comparison. A forged or missing signature, or a timestamp more than 5 minutes off, returns `401`. A repeated event `id` is acknowledged (`{"status":"duplicate"}`) and has no further effect. The paid amount must equal the order total (or the total in minor units, for providers that send paise/cents).

### Live tracking (SSE)

`GET /api/orders/:id/track` with `Authorization: Bearer <token>` (or `?token=<jwt>` for browser `EventSource`).

| Event | When |
|---|---|
| `snapshot` | immediately on connect |
| `payment` | payment confirmed |
| `status` | order status changed |
| `rider_assigned` | a rider accepted the order |
| `location` | rider pinged: new position and recomputed ETA |

Every event carries `{order_id, status, rider_id, rider_location:{lat,lng}, rider_location_at, rider_online, eta_seconds, eta_at}`. The stream closes after `DELIVERED` or `CANCELLED`. A keep-alive comment is sent every 15 s.

```bash
curl -N -H "Authorization: Bearer $CUSTOMER" $BASE/api/orders/$ORDER_ID/track
```

### AI support

`POST /api/support/ask` `{"question": "Why is my order late?", "order_id": "<optional>"}`.
The assistant can only call four read-only tools (`list_my_orders`, `get_order_status`, `get_rider_tracking`, `get_delay_analysis`), scoped to the caller. It answers from tool output and says so when an order is not found. The response lists `tools_used` and, for delay questions, a structured `delay` object whose `reason` is one of `payment_pending`, `restaurant_delay`, `no_rider_available`, `rider_delay`, `on_time`. Without `ANTHROPIC_API_KEY` a deterministic fallback uses the same tools. `GET /api/support/delay-report` (admin) aggregates those reasons over all active orders for ops.

## Simulator and tests

```bash
python3 scripts/simulate.py --base http://localhost:8080 --admin-key local-admin-key \
   --riders 100 --orders 300 --duration 120
```
It creates riders and customers through the eval hook, places orders over the window, pays through signed webhooks, has restaurants mark READY, and has riders accept (ignoring 5% of offers on purpose so timeouts happen), pick up and deliver. At the end it prints the server's own invariant check and a PASS/FAIL line.

`mvn test` runs the state machine, signature, ETA and dispatch race tests.

## Feature status

| Item | Status |
|---|---|
| M1 Auth, roles, validation, one error format | done |
| M2 State machine, idempotent order creation | done |
| M3 Rider locations, 60 s offline rule | done (Postgres UNLOGGED table, see ARCHITECTURE.md) |
| M4 Dispatch, 30 s accept window, concurrency safety | done, race test included |
| M5 SSE tracking with live ETA | done |
| M6 Signed, idempotent payment webhook | done |
| M7 AI support and delay classification | done |
| G1 Dispatch race integration tests | done (needs Docker) |
| G2 Simulator | done |
| Bonus: rate limiting | done (per-caller token bucket) |
| Bonus: batching two orders per rider, surge-aware assignment | not done |

## Known limitations

- Tracking fan-out is in-process, so the app runs as a single instance. Scaling out needs Redis pub/sub (see ARCHITECTURE.md).
- Rider selection scans the `rider_locations` table (one row per rider). That is fine for thousands of riders, not millions.
- ETA is straight-line distance times a detour factor at a fixed average speed. No live traffic.

## AI usage log

I used Claude (Anthropic) as a pair-programming assistant: it drafted the first version of the Spring Boot code, SQL schema, tests, simulator and documentation from my problem statement and my stack choice (Java). I reviewed the code, and the design decisions (database-enforced assignment, Postgres queue, derived online state, signed webhook handling) are explained in ARCHITECTURE.md. The support feature calls Claude at runtime only when `ANTHROPIC_API_KEY` is set.

## Deploying

See [SUBMISSION.md](SUBMISSION.md) for the step-by-step used for the live deployment (Render for the app, Neon for Postgres).
