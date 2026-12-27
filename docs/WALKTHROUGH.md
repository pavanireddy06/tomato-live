# Walkthrough prep (read this before the interview)

Be ready to open the file and walk through the code for each answer.

## 1. How do you prevent double assignment?
Short version: the database enforces it, not the application.
- `offers` has a partial unique index on `order_id` for live statuses, so two live offers for one order cannot exist (`V1__init.sql`).
- `OfferService.doAccept` locks the order row, then the offer row, then does guarded updates: `active_load < capacity` for the rider, `rider_id is null and status = 'READY'` for the order. Zero rows updated means someone else won, and we return 409.
- `DispatchService` uses `FOR UPDATE ... SKIP LOCKED` on the rider row so parallel dispatchers do not pick the same rider.
- `riders` has a CHECK constraint as a final backstop.
Follow-up you should expect: "what if two accepts for the same offer arrive together?" The second waits on the offer row lock, then sees `ACCEPTED` and returns the same successful result (idempotent). "What if two riders accept two different offers for the same order?" Impossible: only one live offer per order exists.

## 2. What happens when a rider accepts after the timeout?
`doAccept` checks `expires_at > clock_timestamp()` inside the transaction, so a late accept gets 409 `OFFER_EXPIRED` even if the expiry job has not run. It also marks the offer expired and requeues the order. The expiry job and accept both lock the offer row, so only one of them can win.

## 3. How do location writes scale?
Latest position only, one upsert per ping into an UNLOGGED table without secondary indexes (HOT updates, no WAL). Separate from the `riders` row so pings never block dispatch. Numbers: 100 riders = 20 writes/s; 5,000 riders = 1,000 writes/s. Beyond that, Redis GEO or PostGIS (only `LocationService` and the candidate query change). Honest trade-off: UNLOGGED data is lost on a DB crash, and riders re-ping within 5 s.

## Other likely questions
- *Why a Postgres queue instead of Kafka/Redis?* Job creation is in the same transaction as the status change, `SKIP LOCKED` gives safe multi-worker claiming, one fewer service. Limit: polling every 100 ms and DB load at very high job rates.
- *What if a worker crashes mid-dispatch?* Claim, handler and delete are one transaction, so it rolls back and the job is retried. `OfflineSweeper.requeueStuckOrders` is a second safety net.
- *Why is "online" derived rather than a flag?* A flag needs a writer to flip it; deriving it from `updated_at` cannot go stale.
- *Webhook replay?* Event id primary key plus order row lock for idempotency; 5 minute timestamp window; constant-time HMAC over the raw bytes.
- *Why SSE not WebSocket?* One-way server push, works over plain HTTP, built-in reconnect.
- *How is the AI grounded?* Tools only, caller-scoped, system prompt forbids answers without tool output, delay reason from a deterministic classifier.
- *What would break first under load?* The in-memory SSE hub (single instance) and the table scan for nearest rider.
