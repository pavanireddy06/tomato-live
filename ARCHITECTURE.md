# Architecture

## Overview

```
                       +--------------------------- one Spring Boot process ---------------------------+
 customer app ──HTTP──▶│ Order API ──▶ orders (state machine, idempotency)                              │
 restaurant ──HTTP────▶│                 │ READY                                                        │
 rider app ─pings 5s──▶│ Rider API ──▶ rider_locations (UNLOGGED, 1 row/rider)                          │
 payment provider ────▶│ Webhook (HMAC) ─▶ orders PLACED→ACCEPTED                                       │
                       │                 ▼                                                              │
                       │            jobs table (Postgres queue, SKIP LOCKED)                            │
                       │                 ▼                                                              │
                       │      Job workers ×4: DISPATCH / EXPIRE_OFFER ──▶ offers                        │
                       │                                                                                │
 customer ◀──SSE───────│ Tracking hub ◀── status changes, rider pings (ETA recomputed)                  │
 customer ──HTTP──────▶│ Support API ──▶ tools (read-only SQL) ──▶ Claude or deterministic fallback     │
                       +--------------------------------------------------------------------------------+
                                              PostgreSQL
```

Modules (packages under `com.tomato.live`): `auth`, `orders`, `payments`, `riders`, `dispatch`, `tracking`, `support`, `common`, `config`.

## Data model (Flyway `V1__init.sql`)

- `actors` (customer, restaurant, rider, admin) with an optional location. `riders` holds `capacity` and `active_load`.
- `orders`: status, payment status, total, items (jsonb), pickup and dropoff points, assigned rider, per-stage timestamps, and `(customer_id, idempotency_key)` unique.
- `offers`: one row per offer to a rider, with `expires_at`.
- `rider_locations`: latest position per rider.
- `order_events`: append-only audit trail, used by the support assistant and for debugging.
- `payment_events`: provider event ids already processed.
- `jobs`: the work queue.

## Preventing double assignment (and over-capacity)

Correctness lives in Postgres, so it holds across threads, workers and instances.

1. **One live offer per order.** `create unique index ... on offers(order_id) where status in ('PENDING','ACCEPTED')`. A second concurrent offer or acceptance for the same order violates the index.
2. **Accept is one transaction of guarded updates.**
   - lock the order row, then the offer row;
   - the offer must still be `PENDING` and `expires_at > clock_timestamp()`;
   - `update riders set active_load = active_load + 1 where id = ? and active_load < capacity`, and if 0 rows changed the accept fails with `RIDER_AT_CAPACITY`;
   - `update orders set rider_id = ? where id = ? and rider_id is null and status = 'READY'`, and if 0 rows changed the load is released and the accept fails with `ORDER_UNAVAILABLE`.
3. **Capacity backstop.** `check (active_load >= 0 and active_load <= capacity)` on `riders`: even a bug in application code cannot overbook a rider.
4. **Parallel dispatchers pick different riders.** The candidate query ends with `FOR UPDATE OF r SKIP LOCKED`, so two workers dispatching two orders at once never lock (and offer to) the same rider row. Pending offers count against capacity when choosing candidates, so riders are not offered more than they can take.
5. **Lock order is always order → offer → rider** in accept, cancel and dispatch, so these paths cannot deadlock one another.

`GET /api/admin/invariants` re-checks all of this on live data, and `DispatchRaceTest` hammers accept from 20 threads against a real Postgres.

## Accept after the timeout

The accept transaction itself checks `expires_at > clock_timestamp()` (not the transaction start time, because the transaction may have waited for a lock). A late accept gets `409 OFFER_EXPIRED` even if the expiry job has not run yet, and as a side effect the offer is marked expired and the order is re-queued. The expiry job (`EXPIRE_OFFER`, scheduled at `expires_at`) runs `update offers set status = 'EXPIRED' where id = ? and status = 'PENDING' and expires_at <= now()`. Both paths lock the offer row, so exactly one of "accepted" and "expired" wins, and the loser sees the winner's status.

## Dispatch pipeline

- `READY` is written in the same transaction as a `DISPATCH` job, so the job exists if and only if the status change committed.
- Workers claim a job with `FOR UPDATE SKIP LOCKED`, run the handler and delete the job in **one transaction**. A crash rolls everything back and the job is picked up again. Failures retry with backoff (up to 20 attempts).
- `DISPATCH`: lock the order, make sure it is still `READY` and unassigned, expire any stale pending offer, pick the nearest online rider within `DISPATCH_RADIUS_KM` who has spare capacity and has not been offered this order in the last 2 minutes, insert the offer and schedule `EXPIRE_OFFER`. No candidate means retry in 3 s (up to 30 minutes).
- A rider is **online** while their last ping is under 60 s old. This is derived from `rider_locations.updated_at`, so there is no flag that can go stale. A sweeper releases pending offers of riders who went silent, and requeues any READY order that has lost its job.

## Rider locations: how writes scale

Each ping is a single upsert into an `UNLOGGED` table with one row per rider (latest position only):

- no WAL, so writes are cheap;
- `fillfactor = 70` and no secondary indexes, so updates are HOT (in place);
- rider rows (capacity, load) are in a separate table, so pings never contend with dispatch locks.

100 riders pinging every 5 s is 20 writes/s, trivial. A city of 5,000 riders is 1,000 writes/s, still comfortable for one Postgres. The ping handler also does one indexed lookup of the rider's active orders, and skips it entirely when nobody is subscribed to tracking. The nearest-rider query scans the small `rider_locations` table. **Trade-off:** UNLOGGED data is lost on a database crash, which is acceptable because riders re-ping within 5 s.

To go beyond that: put positions in Redis (`GEOADD` + `GEOSEARCH`, with `last_seen` in a sorted set) or PostGIS with a GiST index. Only `LocationService` and the candidate query change.

## Realtime tracking and ETA

`TrackingHub` keeps SSE emitters per order. Events are published after the originating transaction commits (status, payment, rider assigned) and on each rider ping (position plus recomputed ETA). ETA = remaining distance x 1.3 detour factor / 22 km/h, with a 1 minute floor. While READY with a rider it covers rider → restaurant → customer, after pickup rider → customer. **Trade-off:** the hub is in memory, so tracking needs a single instance; with several instances a Redis pub/sub channel per order would replace `publish`.

## Payments

The signature is verified over the raw bytes with a constant-time compare and a 5 minute window. Processing is idempotent twice over: the provider event id is a primary key in `payment_events`, and the order row is locked first, so concurrent deliveries serialise. Only `payment.succeeded` for a `PLACED` order moves it to `ACCEPTED`; a payment for a cancelled order is marked `REFUND_PENDING`.

## AI support

Read-only tools (`list_my_orders`, `get_order_status`, `get_rider_tracking`, `get_delay_analysis`) run SQL scoped to the caller; foreign and unknown ids return the same `order_not_found`. The system prompt forbids answering without tool results and treats tool output as data. Delay reasons come from a deterministic classifier over the order's timestamps (fixed enum), not from the model, so ops can aggregate them and tests can assert them. Without an API key (or if the call fails) a rule-based path answers from the same tools.

## Trade-offs and what I would do next

- Postgres for everything (queue, locations) keeps one dependency and gives transactional guarantees; Redis would win at much higher ping volume.
- Single-instance SSE hub. Next: Redis pub/sub.
- Batching two orders on one route and surge-aware assignment: the offer model and capacity accounting already support a rider holding several orders, so these would be a smarter candidate query (route detour cost, demand multiplier).
- Add Micrometer metrics (time from READY to accepted, offer expiry rate).
